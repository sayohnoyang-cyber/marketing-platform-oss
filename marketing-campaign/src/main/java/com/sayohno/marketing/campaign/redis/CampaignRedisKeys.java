package com.sayohno.marketing.campaign.redis;

import com.sayohno.marketing.common.redis.RedisKeyPolicy;

/**
 * 活动域 Redis 键名收口定义，统一经由 RedisKeyPolicy 校验命名规范。
 */
public final class CampaignRedisKeys {
    public static final String RATELIMIT_INVALIDATION_CHANNEL =
            RedisKeyPolicy.require("campaign:ratelimit:evict");

    private CampaignRedisKeys() {
    }

    public static String page(long activityId) {
        return RedisKeyPolicy.require("campaign:page:" + activityId);
    }

    public static String rateLimitPrefix(long activityId, String policyPart) {
        return RedisKeyPolicy.require("campaign:rate:{" + activityId + "}:" + policyPart);
    }

    public static String rateLimitUser(long activityId, String userPart) {
        return RedisKeyPolicy.require("campaign:rate:{" + activityId + "}:user:" + userPart);
    }

    public static String publicEntryRateLimit(String key, long minuteSlot) {
        return RedisKeyPolicy.require("campaign:public-entry:rl:" + key + ":" + minuteSlot);
    }
}
