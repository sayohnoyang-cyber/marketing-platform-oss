package com.sayohno.marketing.campaign.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.sayohno.marketing.campaign.redis.CampaignRedisKeys;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 活动人群资格（新客领取活动 / 会员专享活动）无库化缓存与新客防并发占位服务：
 * 1. L2 Redis Hash（campaign:elig:u:{merchantId}:{userId}）存 {c: 0|1, r: 0|1}，自然兼容 64 位雪花 userId 且无 BigKey；
 * 2. L1 本机 Caffeine 仅缓存单调不可逆的“已领过老客”（c=1），老客刷单 0 DB + 0 Redis 秒拒；
 *    可逆的会员资格（r）不放长 L1，核销/退券时通过 VoucherLifecycleHook 删 L2 立即生效；
 * 3. 新客异步在途并发双抢防护：campaign:elig:newlock:{merchantId}:{userId}（120s TTL，同 requestId 可重入，失败/完成 CAS 释放）。
 */
@Service
public class CampaignEligibilityCache {
    public static final long NEW_LOCK_TTL_SECONDS = 120L;
    private static final Duration CLAIMED_TTL = Duration.ofHours(24);
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(10);
    private static final String FIELD_CLAIMED = "c";
    private static final String FIELD_REDEEMED = "r";

    private static final DefaultRedisScript<Long> ACQUIRE_NEW_LOCK = new DefaultRedisScript<>("""
            local cur = redis.call('GET', KEYS[1])
            if not cur or cur == ARGV[1] then
                redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
                return 1
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<Long> RELEASE_NEW_LOCK = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final VoucherClaimService claimService;
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    /** 仅缓存不可逆老客（c=1），一旦用户在该商家领过任意一张券即永久不再是新客。 */
    private final Cache<String, Boolean> nonNewCustomerCache = Caffeine.newBuilder()
            .maximumSize(200_000)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();

    @Autowired
    public CampaignEligibilityCache(VoucherClaimService claimService,
                                    ObjectProvider<StringRedisTemplate> redisProvider) {
        this.claimService = claimService;
        this.redisProvider = redisProvider;
    }

    /**
     * 判断用户是否在该商家领过任意券（用于「新客领取活动」拦截）。
     */
    public boolean hasMerchantVoucher(long userId, long merchantId) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return claimService.hasMerchantVoucher(userId, merchantId);
        }
        String localKey = localKey(merchantId, userId);
        if (Boolean.TRUE.equals(nonNewCustomerCache.getIfPresent(localKey))) {
            return true;
        }
        EligibilityState state = loadOrFetch(redis, merchantId, userId);
        if (state.claimed()) {
            nonNewCustomerCache.put(localKey, Boolean.TRUE);
        }
        return state.claimed();
    }

    /**
     * 判断用户是否在该商家当前拥有已核销（未退款）的券（用于「会员专享活动」放行）。
     */
    public boolean hasRedeemedMerchantVoucher(long userId, long merchantId) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return claimService.hasRedeemedMerchantVoucher(userId, merchantId);
        }
        return loadOrFetch(redis, merchantId, userId).redeemed();
    }

    /**
     * 校验活动人群资格（兼容原有错误提示文案）。
     */
    public String checkEligibilityFailure(String activityType, long merchantId, long userId) {
        if ("新客领取活动".equals(activityType) && hasMerchantVoucher(userId, merchantId)) {
            return "本活动仅限新用户参与";
        }
        if ("会员专享活动".equals(activityType) && !hasRedeemedMerchantVoucher(userId, merchantId)) {
            return "本活动仅限已有核销记录的会员参与";
        }
        return null;
    }

    /**
     * 新客异步并发在途占位锁（120s TTL，同 lockToken 可重入，防止新客并发不同 requestId 双抢）。
     * 无 Redis 环境下默认放行。
     */
    public boolean tryAcquireNewCustomerLock(long merchantId, long userId, String lockToken) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null || lockToken == null || lockToken.isBlank()) {
            return true;
        }
        try {
            Long acquired = redis.execute(ACQUIRE_NEW_LOCK,
                    List.of(CampaignRedisKeys.eligibilityNewLock(merchantId, userId)),
                    lockToken, String.valueOf(NEW_LOCK_TTL_SECONDS));
            return Long.valueOf(1L).equals(acquired);
        } catch (RuntimeException ignored) {
            // Redis 抖动时不误拒正常新客，交由单场限领兜底
            return true;
        }
    }

    /**
     * CAS 释放新客占位锁：仅当持有者 token 一致时删除，防止误删其他请求的锁。
     */
    public void releaseNewCustomerLock(long merchantId, long userId, String lockToken) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null || lockToken == null || lockToken.isBlank()) {
            return;
        }
        try {
            redis.execute(RELEASE_NEW_LOCK,
                    List.of(CampaignRedisKeys.eligibilityNewLock(merchantId, userId)),
                    lockToken);
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * 发券落库成功后调用：标记本机 L1 为不可逆老客，删除 L2 避免残缺 Hash，并清理新客占位锁。
     */
    public void onVoucherIssued(long merchantId, long userId) {
        nonNewCustomerCache.put(localKey(merchantId, userId), Boolean.TRUE);
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            redis.delete(List.of(
                    CampaignRedisKeys.eligibilityUser(merchantId, userId),
                    CampaignRedisKeys.eligibilityNewLock(merchantId, userId)
            ));
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * 核销或整单退券成功后调用：删除 L2 资格缓存（不写入残缺 Hash），下次校验按需精准回源。
     */
    public void invalidateUser(long merchantId, long userId) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            redis.delete(CampaignRedisKeys.eligibilityUser(merchantId, userId));
        } catch (RuntimeException ignored) {
        }
    }

    public static String lockToken(long planId, long inventoryId, String requestId) {
        return planId + ":" + inventoryId + ":" + (requestId == null ? "" : requestId.trim());
    }

    private EligibilityState loadOrFetch(StringRedisTemplate redis, long merchantId, long userId) {
        String key = CampaignRedisKeys.eligibilityUser(merchantId, userId);
        try {
            Map<Object, Object> entries = redis.opsForHash().entries(key);
            if (entries != null && entries.containsKey(FIELD_CLAIMED) && entries.containsKey(FIELD_REDEEMED)) {
                boolean claimed = "1".equals(String.valueOf(entries.get(FIELD_CLAIMED)));
                boolean redeemed = "1".equals(String.valueOf(entries.get(FIELD_REDEEMED)));
                return new EligibilityState(claimed, redeemed);
            }
        } catch (RuntimeException ignored) {
            // Redis 异常时回源 DB，保障业务可用性
            return fetchFromDatabase(merchantId, userId);
        }
        EligibilityState fresh = fetchFromDatabase(merchantId, userId);
        try {
            redis.opsForHash().putAll(key, Map.of(
                    FIELD_CLAIMED, fresh.claimed() ? "1" : "0",
                    FIELD_REDEEMED, fresh.redeemed() ? "1" : "0"
            ));
            redis.expire(key, fresh.claimed() ? CLAIMED_TTL : DEFAULT_TTL);
        } catch (RuntimeException ignored) {
        }
        return fresh;
    }

    private EligibilityState fetchFromDatabase(long merchantId, long userId) {
        boolean claimed = claimService.hasMerchantVoucher(userId, merchantId);
        boolean redeemed = claimed && claimService.hasRedeemedMerchantVoucher(userId, merchantId);
        return new EligibilityState(claimed, redeemed);
    }

    private static String localKey(long merchantId, long userId) {
        return merchantId + ":" + userId;
    }

    private record EligibilityState(boolean claimed, boolean redeemed) {
    }
}
