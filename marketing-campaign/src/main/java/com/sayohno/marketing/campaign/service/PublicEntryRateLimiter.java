package com.sayohno.marketing.campaign.service;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.redis.RedisKeyPolicy;
import com.sayohno.marketing.common.result.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 活动免登录公开入口（/entry、/visit）频率限流器。
 * 优先使用 Redis 分布式固定时间窗计数；无 Redis 或 Redis 异常时自动降级为单机限流，防止高频刷库 DoS。
 */
@Component
public class PublicEntryRateLimiter {
    private static final Logger log = LoggerFactory.getLogger(PublicEntryRateLimiter.class);
    private static final int DEFAULT_LIMIT_PER_MINUTE = 120;
    private static final long WINDOW_SECONDS = 60L;
    private static final int MAX_LOCAL_KEYS = 20_000;

    private final StringRedisTemplate redisTemplate;
    private final MarketingProperties properties;
    private final int limitPerMinute;
    private final ConcurrentHashMap<String, WindowCounter> localCounters = new ConcurrentHashMap<>();

    @Autowired
    public PublicEntryRateLimiter(ObjectProvider<StringRedisTemplate> redisProvider, MarketingProperties properties) {
        this(redisProvider == null ? null : redisProvider.getIfAvailable(), properties, DEFAULT_LIMIT_PER_MINUTE);
    }

    PublicEntryRateLimiter(StringRedisTemplate redisTemplate, MarketingProperties properties, int limitPerMinute) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.limitPerMinute = Math.max(1, limitPerMinute);
    }

    public void checkEntry(HttpServletRequest request) {
        String clientKey = normalizeClientKey(request == null ? null : request.getRemoteAddr());
        checkEntry(clientKey);
    }

    public void checkEntry(String clientKey) {
        String normalized = normalizeClientKey(clientKey);
        long bucket = Instant.now().getEpochSecond() / WINDOW_SECONDS;
        boolean allowed = allowDistributedOrLocal(normalized, bucket);
        if (!allowed) {
            throw new BizException(ErrorCode.RATE_LIMITED, "当前活动入口访问过于频繁，请稍后重试");
        }
    }

    private boolean allowDistributedOrLocal(String clientKey, long bucket) {
        if (redisTemplate != null && properties != null && properties.getRedis().isEnabled()) {
            try {
                String key = RedisKeyPolicy.require("campaign:ratelimit:public-entry:" + clientKey + ":" + bucket);
                Long count = redisTemplate.opsForValue().increment(key);
                if (count != null && count == 1L) {
                    redisTemplate.expire(key, Duration.ofSeconds(WINDOW_SECONDS + 5L));
                }
                return count == null || count <= limitPerMinute;
            } catch (RuntimeException exception) {
                log.warn("公开活动入口 Redis 限流失败，已降级单机限流 client={}", clientKey, exception);
            }
        }
        return allowLocal(clientKey, bucket);
    }

    private boolean allowLocal(String clientKey, long bucket) {
        if (localCounters.size() > MAX_LOCAL_KEYS) {
            localCounters.entrySet().removeIf(entry -> entry.getValue().bucket < bucket);
            if (localCounters.size() > MAX_LOCAL_KEYS) {
                localCounters.clear();
            }
        }
        WindowCounter counter = localCounters.compute(clientKey, (k, existing) -> {
            if (existing == null || existing.bucket != bucket) {
                return new WindowCounter(bucket);
            }
            return existing;
        });
        return counter.count.incrementAndGet() <= limitPerMinute;
    }

    private static String normalizeClientKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        return raw.trim().replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static final class WindowCounter {
        private final long bucket;
        private final AtomicInteger count = new AtomicInteger(0);

        private WindowCounter(long bucket) {
            this.bucket = bucket;
        }
    }
}
