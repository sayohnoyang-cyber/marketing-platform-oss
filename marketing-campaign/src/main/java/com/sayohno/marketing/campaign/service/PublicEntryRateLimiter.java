package com.sayohno.marketing.campaign.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.sayohno.marketing.campaign.redis.CampaignRedisKeys;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 活动公开免登录入口（/entry、/visit）频率限流器：
 * 防止未登录脚本高频请求同步刷库引发数据库连接池耗尽或 DoS 攻击。
 * 优先使用 Redis 固定窗口计数（多实例共享），无 Redis 或 Redis 异常时自动降级为本地 Caffeine 限流。
 */
@Component
public class PublicEntryRateLimiter {
    static final int DEFAULT_MAX_REQUESTS_PER_MINUTE = 240;
    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final int maxPerMinute;
    private final Cache<String, AtomicInteger> localBuckets = Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterWrite(WINDOW)
            .build();

    @Autowired
    public PublicEntryRateLimiter(ObjectProvider<StringRedisTemplate> redisProvider) {
        this(redisProvider, DEFAULT_MAX_REQUESTS_PER_MINUTE);
    }

    PublicEntryRateLimiter(ObjectProvider<StringRedisTemplate> redisProvider, int maxPerMinute) {
        this.redisProvider = redisProvider;
        this.maxPerMinute = Math.max(1, maxPerMinute);
    }

    public void checkAllowed(String scope, String clientKey) {
        String key = (scope == null ? "entry" : scope) + ":" + (clientKey == null || clientKey.isBlank() ? "unknown" : clientKey);
        long count = increment(key);
        if (count > maxPerMinute) {
            throw new BizException(ErrorCode.RATE_LIMITED, "访问过于频繁，请稍后再试");
        }
    }

    private long increment(String key) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis != null) {
            try {
                long minuteSlot = System.currentTimeMillis() / 60_000L;
                String redisKey = CampaignRedisKeys.publicEntryRateLimit(key, minuteSlot);
                Long value = redis.opsForValue().increment(redisKey);
                if (value != null) {
                    if (value == 1L) {
                        redis.expire(redisKey, WINDOW.plusSeconds(10));
                    }
                    return value;
                }
            } catch (RuntimeException ignored) {
                // Redis 抖动时回退到本地窗口，保障公开活动入口不中断且仍有基础防护
            }
        }
        AtomicInteger counter = localBuckets.get(key, k -> new AtomicInteger(0));
        return counter == null ? 1L : counter.incrementAndGet();
    }
}
