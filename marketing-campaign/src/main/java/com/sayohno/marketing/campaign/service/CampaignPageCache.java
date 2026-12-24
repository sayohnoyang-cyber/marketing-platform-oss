package com.sayohno.marketing.campaign.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.sayohno.marketing.campaign.redis.CampaignRedisKeys;
import com.sayohno.marketing.common.tx.TransactionHooks;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 活动落地页与领券前置双层读缓存：
 * 1. L1 本机有界 Caffeine（Redis 启用时 10 秒短缓，无 Redis 时 30 秒，消除单活动热点 Key 与反复 JSON 反序列化）；
 * 2. L2 Redis 共享快照（TTL 5 分钟）；
 * 3. 所有活动、渠道、券模板、投放变更均在事务提交后删 L2 + 清本机 L1 + Redis Pub/Sub 跨实例广播失效；
 * 4. 内置 5 秒负缓存与进程内 Singleflight 防击穿。
 */
@Service
public class CampaignPageCache {
    public static final String INVALIDATION_CHANNEL = CampaignRedisKeys.PAGE_INVALIDATION_CHANNEL;
    private static final Duration REDIS_TTL = Duration.ofMinutes(5);
    private static final Duration NEGATIVE_TTL = Duration.ofSeconds(5);
    private static final long LOCAL_TTL_WITH_REDIS_NANOS = Duration.ofSeconds(10).toNanos();
    private static final long LOCAL_TTL_STANDALONE_NANOS = Duration.ofSeconds(30).toNanos();
    private static final long NEGATIVE_LOCAL_TTL_NANOS = NEGATIVE_TTL.toNanos();
    private static final String REDIS_MISS_MARKER = "__MISS__";

    private final ObjectProvider<StringRedisTemplate> redis;
    private final ObjectMapper json;
    private final ObjectProvider<OfferStockGateway> stockGateway;
    private final Cache<Long, CachedEntry> localCache;
    /** 按活动 ID 维度做进程内 Singleflight 互斥，合并并发回源加载，防止缓存失效瞬间打穿数据库。 */
    private final Map<Long, Object> singleflightLocks = new ConcurrentHashMap<>();

    public CampaignPageCache(ObjectProvider<StringRedisTemplate> redis, ObjectMapper json) {
        this(redis, json, null);
    }

    @Autowired
    public CampaignPageCache(ObjectProvider<StringRedisTemplate> redis,
                             ObjectMapper json,
                             ObjectProvider<OfferStockGateway> stockGateway) {
        this.redis = redis;
        this.json = json;
        this.stockGateway = stockGateway;
        this.localCache = Caffeine.newBuilder()
                .maximumSize(5_000)
                .expireAfter(new Expiry<Long, CachedEntry>() {
                    @Override
                    public long expireAfterCreate(Long key, CachedEntry value, long currentTime) {
                        return value.ttlNanos();
                    }

                    @Override
                    public long expireAfterUpdate(Long key, CachedEntry value, long currentTime, long currentDuration) {
                        return value.ttlNanos();
                    }

                    @Override
                    public long expireAfterRead(Long key, CachedEntry value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    public PageSnapshot getOrLoad(long activityId, Supplier<PageSnapshot> loader) {
        CachedEntry cached = read(activityId);
        if (cached != null) {
            return cached.snapshot();
        }
        Object lock = singleflightLocks.computeIfAbsent(activityId, ignored -> new Object());
        try {
            synchronized (lock) {
                // 双重检查：并发线程排队进入后直接复用先行线程已回填的缓存结果。
                CachedEntry doubleChecked = read(activityId);
                if (doubleChecked != null) {
                    return doubleChecked.snapshot();
                }
                PageSnapshot loaded = loader.get();
                if (loaded != null) {
                    write(activityId, loaded);
                } else {
                    writeMiss(activityId);
                }
                return loaded;
            }
        } finally {
            singleflightLocks.remove(activityId, lock);
        }
    }

    public void evict(long activityId) {
        TransactionHooks.afterCommit(() -> {
            localCache.invalidate(activityId);
            var cache = redis.getIfAvailable();
            if (cache != null) {
                try {
                    cache.delete(key(activityId));
                } catch (RuntimeException ignored) {
                }
                try {
                    cache.convertAndSend(INVALIDATION_CHANNEL, String.valueOf(activityId));
                } catch (RuntimeException ignored) {
                }
            }
        });
    }

    /**
     * 处理来自 Redis Pub/Sub 的活动页快照跨节点失效广播。
     */
    public void handleInvalidation(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        try {
            localCache.invalidate(Long.parseLong(message.trim()));
        } catch (NumberFormatException ignored) {
        }
    }

    /**
     * 通过 OfferStockGateway 读取投放实时剩余库存，消除跨模块硬编码拼接 coupon Redis 键。
     */
    public Integer readLiveRemaining(Long planId, long inventoryId) {
        if (planId == null || stockGateway == null) {
            return null;
        }
        OfferStockGateway gateway = stockGateway.getIfAvailable();
        if (gateway == null) {
            return null;
        }
        try {
            return gateway.readAllocationRemaining(planId, inventoryId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    public Map<String, Object> warm(long activityId, Supplier<PageSnapshot> loader) {
        PageSnapshot snapshot = loader.get();
        if (snapshot == null) {
            return Map.of("status", "FAILED", "detail", "活动不存在，无法预热读缓存");
        }
        var cache = redis.getIfAvailable();
        if (cache == null) {
            writeLocal(activityId, snapshot, LOCAL_TTL_STANDALONE_NANOS);
            return Map.of("status", "UNVERIFIED", "detail", "Redis未启用，已预热本机活动读缓存");
        }
        try {
            String serialized = json.writeValueAsString(snapshot);
            cache.opsForValue().set(key(activityId), serialized, REDIS_TTL);
            writeLocal(activityId, snapshot, LOCAL_TTL_WITH_REDIS_NANOS);
            String readBack = cache.opsForValue().get(key(activityId));
            boolean matched = serialized.equals(readBack);
            return Map.of("status", matched ? "SUCCEEDED" : "FAILED",
                    "detail", matched ? "本场活动热点读缓存（含渠道与券展示规则）已写入并读回" : "活动读缓存不一致");
        } catch (Exception exception) {
            return Map.of("status", "FAILED", "detail", "活动读缓存无法验证");
        }
    }

    private CachedEntry read(long activityId) {
        CachedEntry local = localCache.getIfPresent(activityId);
        if (local != null) {
            return local;
        }
        var cache = redis.getIfAvailable();
        if (cache == null) {
            return null;
        }
        try {
            String raw = cache.opsForValue().get(key(activityId));
            if (raw != null && !raw.isBlank()) {
                if (REDIS_MISS_MARKER.equals(raw)) {
                    CachedEntry miss = new CachedEntry(null, NEGATIVE_LOCAL_TTL_NANOS);
                    localCache.put(activityId, miss);
                    return miss;
                }
                PageSnapshot snapshot = json.readValue(raw, PageSnapshot.class);
                CachedEntry entry = new CachedEntry(snapshot, LOCAL_TTL_WITH_REDIS_NANOS);
                localCache.put(activityId, entry);
                return entry;
            }
        } catch (Exception ignored) {
            try {
                cache.delete(key(activityId));
            } catch (RuntimeException ignored2) {
            }
        }
        return null;
    }

    private void write(long activityId, PageSnapshot snapshot) {
        var cache = redis.getIfAvailable();
        if (cache != null) {
            try {
                cache.opsForValue().set(key(activityId), json.writeValueAsString(snapshot), REDIS_TTL);
            } catch (Exception ignored) {
            }
            writeLocal(activityId, snapshot, LOCAL_TTL_WITH_REDIS_NANOS);
            return;
        }
        writeLocal(activityId, snapshot, LOCAL_TTL_STANDALONE_NANOS);
    }

    private void writeMiss(long activityId) {
        localCache.put(activityId, new CachedEntry(null, NEGATIVE_LOCAL_TTL_NANOS));
        var cache = redis.getIfAvailable();
        if (cache != null) {
            try {
                cache.opsForValue().set(key(activityId), REDIS_MISS_MARKER, NEGATIVE_TTL);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void writeLocal(long activityId, PageSnapshot snapshot, long ttlNanos) {
        localCache.put(activityId, new CachedEntry(snapshot, ttlNanos));
    }

    private String key(long activityId) {
        return CampaignRedisKeys.page(activityId);
    }

    private record CachedEntry(PageSnapshot snapshot, long ttlNanos) {
    }

    public record ChannelSnapshot(long id, String code, String name, int status) {
    }

    public record PageSnapshot(
            long activityId,
            long merchantId,
            String name,
            String activityType,
            int status,
            int version,
            LocalDateTime warmupStartTime,
            LocalDateTime startTime,
            LocalDateTime endTime,
            Long mainLinkId,
            Integer mainEnabled,
            Integer mainLinkEnableStatus,
            Long planId,
            Long inventoryId,
            Integer quantity,
            Integer claimed,
            Integer maxClaimsPerUser,
            Map<String, Object> publicOffer,
            Map<String, ChannelSnapshot> channels,
            OfferPlanStatus planStatus,
            LocalDateTime planUsableFrom,
            LocalDateTime planUsableUntil,
            Integer planMaxClaimsPerUser,
            IssuerScope planIssuerScope,
            InventoryStatus inventoryStatus
    ) {
        /**
         * 兼容旧版 19 参构造器，确保既有单元测试及反序列化向后兼容。
         */
        public PageSnapshot(
                long activityId,
                long merchantId,
                String name,
                String activityType,
                int status,
                int version,
                LocalDateTime warmupStartTime,
                LocalDateTime startTime,
                LocalDateTime endTime,
                Long mainLinkId,
                Integer mainEnabled,
                Integer mainLinkEnableStatus,
                Long planId,
                Long inventoryId,
                Integer quantity,
                Integer claimed,
                Integer maxClaimsPerUser,
                Map<String, Object> publicOffer,
                Map<String, ChannelSnapshot> channels
        ) {
            this(activityId, merchantId, name, activityType, status, version,
                    warmupStartTime, startTime, endTime, mainLinkId, mainEnabled, mainLinkEnableStatus,
                    planId, inventoryId, quantity, claimed, maxClaimsPerUser, publicOffer, channels,
                    null, null, null, null, null, null);
        }

        /**
         * 按渠道 ID 查找渠道快照，用于领券热路径 O(N)/O(1) 无库校验渠道启停状态。
         */
        @JsonIgnore
        public ChannelSnapshot findChannelById(long channelId) {
            if (channels == null || channels.isEmpty()) {
                return null;
            }
            for (ChannelSnapshot snapshot : channels.values()) {
                if (snapshot != null && snapshot.id() == channelId) {
                    return snapshot;
                }
            }
            return null;
        }

        @JsonIgnore
        public Map<Long, ChannelSnapshot> channelsById() {
            if (channels == null || channels.isEmpty()) {
                return Map.of();
            }
            Map<Long, ChannelSnapshot> byId = new HashMap<>(channels.size() * 2);
            for (ChannelSnapshot snapshot : channels.values()) {
                if (snapshot != null) {
                    byId.put(snapshot.id(), snapshot);
                }
            }
            return byId;
        }
    }
}
