package com.sayohno.marketing.coupon.stock;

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
}
