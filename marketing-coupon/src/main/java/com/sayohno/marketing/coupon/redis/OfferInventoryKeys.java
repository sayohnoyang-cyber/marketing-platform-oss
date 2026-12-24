package com.sayohno.marketing.coupon.redis;

import com.sayohno.marketing.common.hash.RequestHashes;
import com.sayohno.marketing.common.redis.RedisKeyPolicy;

/**
 * 优惠券与投放库存 Redis 键名约定：
 * 所有键均以 {planId} 作为 Redis Cluster Hash Tag，保证同一方案下的库存、个人限领计数、预扣票据、
 * 幂等状态缓存与在途追踪 ZSet 落在同一个哈希槽（Hash Slot）内，防止多键 Lua 脚本触发 CROSSSLOT 错误。
 */
public final class OfferInventoryKeys {
    private OfferInventoryKeys() {
    }

    public static String planInventory(long planId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory");
    }

    public static String planQuota(long userId, long planId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:quota:" + userId);
    }

    public static String ticket(long planId, long claimTicketId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:ticket:" + claimTicketId);
    }

    public static String inventory(long planId, long inventoryId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId);
    }

    public static String inventoryQuota(long planId, long userId, long inventoryId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":quota:" + userId);
    }

    public static String inventoryTicket(long planId, long inventoryId, long claimTicketId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":ticket:" + claimTicketId);
    }

    /** K5：投放领券幂等与查单共享 Hash 键（requestId 统一做 SHA-256 摘要，杜绝冒号或非法字符污染键结构）。 */
    public static String inventoryIdem(long planId, long inventoryId, long userId, String requestId) {
        String reqIdHash = RequestHashes.sha256(normalizeRequestId(requestId));
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":idem:" + userId + ":" + reqIdHash);
    }

    /** K6：同槽在途预扣超时索引 ZSet，用于检测“扣 Redis 后、写 DB 前”进程崩溃的孤儿预扣。 */
    public static String inventoryPending(long planId, long inventoryId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":pending");
    }

    /** K7：投放库存缓存版本号，用于 adjust/freeze/deleteAllocation 时作废并发中的陈旧回源值。 */
    public static String inventoryEpoch(long planId, long inventoryId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":epoch");
    }

    /** 查单防穿透独立短 TTL 负缓存键（与 K5 物理隔离，避免干扰预扣 Lua 的幂等判定）。 */
    public static String inventoryMiss(long planId, long inventoryId, long userId, String requestId) {
        String reqIdHash = RequestHashes.sha256(normalizeRequestId(requestId));
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":miss:" + userId + ":" + reqIdHash);
    }

    /** needs_stock 并发回源单飞锁键（同槽）。 */
    public static String inventoryRebuildLock(long planId, long inventoryId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":rebuild-lock");
    }

    private static String normalizeRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId 不能为空");
        }
        return requestId.trim();
    }
}
