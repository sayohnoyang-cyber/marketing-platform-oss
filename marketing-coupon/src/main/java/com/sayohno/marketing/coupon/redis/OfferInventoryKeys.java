package com.sayohno.marketing.coupon.redis;

import com.sayohno.marketing.common.redis.RedisKeyPolicy;

/**
 * 优惠券库存与限领相关 Redis Key 生成器。
 * 同一 Lua 脚本访问的所有 Key 统一使用 {planId} 作为 Redis Cluster HashTag，
 * 确保多 Key 原子脚本落在同一 Hash Slot，避免 Cluster 模式下触发 CROSSSLOT 错误。
 */
public final class OfferInventoryKeys {
    private OfferInventoryKeys() {
    }

    public static String planInventory(long planId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory");
    }

    /**
     * 公开券展示规则缓存键（替代旧前缀 coupon:offer:）。
     */
    public static String publicOffer(long planId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:public");
    }

    public static String planQuota(long userId, long planId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:quota:" + userId);
    }

    public static String ticket(long planId, long claimTicketId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:ticket:" + claimTicketId);
    }

    /**
     * 兼容旧单键调用；涉及模板 Lua 事务的键请使用 {@link #ticket(long, long)}。
     */
    public static String ticket(long claimTicketId) {
        return RedisKeyPolicy.require("offer:ticket:{" + claimTicketId + "}");
    }

    public static String inventory(long planId, long inventoryId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId);
    }

    /**
     * 兼容旧单键调用；涉及投放 Lua 事务的键请使用 {@link #inventory(long, long)}。
     */
    public static String inventory(long inventoryId) {
        return RedisKeyPolicy.require("offer:inventory:{" + inventoryId + "}");
    }

    public static String inventoryQuota(long planId, long userId, long inventoryId) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:inventory:" + inventoryId + ":quota:" + userId);
    }

    /**
     * 兼容旧单键调用；涉及投放 Lua 事务的键请使用 {@link #inventoryQuota(long, long, long)}。
     */
    public static String inventoryQuota(long userId, long inventoryId) {
        return RedisKeyPolicy.require("offer:inventory:{" + inventoryId + "}:quota:" + userId);
    }

    public static String inventoryTicket(long planId, long inventoryId, long claimTicketId) {
        return inventoryTicketByKey(planId, inventoryId, Long.toString(claimTicketId));
    }

    public static String inventoryTicket(long inventoryId, long claimTicketId) {
        return inventoryTicketByKey(inventoryId, Long.toString(claimTicketId));
    }

    public static String inventoryTicketByKey(long planId, long inventoryId, String claimKey) {
        return RedisKeyPolicy.require("offer:plan:{" + planId + "}:ticket:inv:" + inventoryId + ":" + claimKey);
    }

    /**
     * 兼容旧单键调用；涉及投放 Lua 事务的键请使用 {@link #inventoryTicketByKey(long, long, String)}。
     */
    public static String inventoryTicketByKey(long inventoryId, String claimKey) {
        return RedisKeyPolicy.require("offer:ticket:inv:{" + inventoryId + "}:" + claimKey);
    }
}
