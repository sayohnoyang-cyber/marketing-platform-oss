package com.sayohno.marketing.identity.session;

import com.sayohno.marketing.common.redis.RedisKeyPolicy;

public final class IdentityRedisKeys {
    private IdentityRedisKeys() {
    }

    public static String session(String token) {
        return RedisKeyPolicy.require("identity:session:" + token);
    }

    /** 登录/注册防爆破限流计数键。 */
    public static String authRateLimit(String action, String clientKey, long windowBucket) {
        return RedisKeyPolicy.require("identity:ratelimit:" + action + ":" + clientKey + ":" + windowBucket);
    }
}
