package com.sayohno.marketing.coupon.stock;

import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;

import java.util.List;

public interface OfferStockGateway {
    StockDecision tryAcquire(long templateId, long userId, int limit, int dbStock, long ttlSeconds, long claimRequestId);

    /**
     * @return 1 已补偿并删除预扣标记；0 预扣标记已不存在，不能再次加库存
     */
    int compensate(long templateId, long userId, int claimSeq, long claimRequestId);

    Integer readHold(long templateId, long claimRequestId);

    void releaseHold(long templateId, long claimRequestId);

    void invalidatePlanStock(long templateId);

    StockDecision tryAcquireAllocation(long inventoryId, long templateId, long userId, int allocationLimit,
                                       int templateLimit, int dbRemaining, long ttlSeconds, long claimRequestId);

    int compensateAllocation(long inventoryId, long templateId, long userId, int templateCount, int allocCount, long claimRequestId);

    HoldMark readAllocationHold(long templateId, long inventoryId, long claimRequestId);

    void releaseAllocationHold(long templateId, long inventoryId, long claimRequestId);

    void increaseAllocationIfPresent(long templateId, long inventoryId, int delta);

    void decreaseAllocationIfPresent(long templateId, long inventoryId, int delta);

    void deleteAllocation(long templateId, long inventoryId);

    /**
     * 读取投放缓存中的实时剩余库存；未启用缓存或尚未初始化时返回 null，避免外部模块硬编码拼接库存 Redis Key。
     */
    default Integer readAllocationRemaining(long templateId, long inventoryId) {
        return null;
    }

    /**
     * 投放预扣前置（先扣 Redis、后落库）：单次同槽 Lua 完成幂等校验、防篡改、扣库存/配额与写入 K4/K5/K6。
     */
    default HoldReservation reserveAllocationHold(long inventoryId, long templateId, long userId, int allocationLimit,
                                                  int templateLimit, int dbRemaining, long ttlSeconds, String requestId,
                                                  String requestHash, String attrHash, String issuerScope,
                                                  long ticketId, long leaseMillis, String expectedEpoch) {
        throw new BizException(ErrorCode.SYSTEM, "当前库存网关不支持预扣前置");
    }

    /**
     * 短事务成功提交 claim_ticket(RESERVED) 后：推进 K5 (H -> R) 并从 K6 pending ZSet 移除。
     */
    default int commitAllocationHold(long templateId, long inventoryId, long userId, String requestId, long ticketId, long ttlSeconds) {
        return 0;
    }

    /**
     * 基于 tid 令牌隔离的投放预扣回补（DB 明确回滚、Sweeper 判死、异步终态失败复用）。
     */
    default int releaseAllocationHold(long inventoryId, long templateId, long userId, String requestId, long ticketId,
                                      String failureReason, long failTtlSeconds, boolean markFailedInIdem) {
        throw new BizException(ErrorCode.SYSTEM, "当前库存网关不支持按令牌回补投放预扣");
    }

    /**
     * 异步/同步 commit() 成功落库发券后：原子删除 K4、清理 K6 并将 K5 推进至终态 S（含 voucherId 与券 JSON）。
     */
    default int finishAllocationHold(long templateId, long inventoryId, long userId, String requestId, long ticketId,
                                     long voucherId, String couponJson, String requestHash, String attrHash,
                                     String issuerScope, int planSeq, int invSeq, long ttlSeconds) {
        releaseAllocationHold(templateId, inventoryId, ticketId);
        return 0;
    }

    /**
     * 查单回源 DB 后条件回填 K5（仅当 K5 缺失或同一 tid 严格单调升级时写入）。
     */
    default int backfillClaimStatus(long templateId, long inventoryId, long userId, String requestId, long ticketId,
                                    String targetState, String requestHash, String attrHash, String issuerScope,
                                    int planSeq, int invSeq, Long voucherId, String couponJson,
                                    String failureReason, long ttlSeconds) {
        return 0;
    }

    /** 读取 K5 幂等与查单快照；不存在或不支持时返回 null。 */
    default CachedClaimState readIdemState(long templateId, long inventoryId, long userId, String requestId) {
        return null;
    }

    /** 检查独立防穿透负缓存键是否命中。 */
    default boolean isClaimMissCached(long templateId, long inventoryId, long userId, String requestId) {
        return false;
    }

    /** 写入查单独立防穿透负缓存键（短 TTL，不污染 K5）。 */
    default void markClaimMissCached(long templateId, long inventoryId, long userId, String requestId, long ttlSeconds) {
    }

    /** 查询指定投放在 K6 pending ZSet 中尚未确认落库的在途预扣总数。 */
    default long countPendingHolds(long templateId, long inventoryId) {
        return 0L;
    }

    /** 扫描已超过悬空租约的待复核在途预扣成员（基于 Redis 服务器时间）。 */
    default List<PendingHoldMember> scanExpiredPendingHolds(long templateId, long inventoryId, int limit) {
        return List.of();
    }

    /** 仅从 K6 pending ZSet 移除指定成员（不回补库存）。 */
    default void removePendingHold(long templateId, long inventoryId, PendingHoldMember member) {
    }

    /** 读取投放缓存版本号 K7（未初始化返回 "0"）。 */
    default String readAllocationEpoch(long templateId, long inventoryId) {
        return "0";
    }

    /** 递增投放缓存版本号 K7（adjust/freeze/deleteAllocation 后作废并发陈旧回源值）。 */
    default long bumpAllocationEpoch(long templateId, long inventoryId) {
        return 0L;
    }

    /** 尝试获取 needs_stock 回源单飞锁。 */
    default boolean tryAcquireRebuildLock(long templateId, long inventoryId, String ownerToken, long leaseMillis) {
        return true;
    }

    /** 按持有者令牌释放 needs_stock 回源单飞锁。 */
    default void releaseRebuildLock(long templateId, long inventoryId, String ownerToken) {
    }
}
