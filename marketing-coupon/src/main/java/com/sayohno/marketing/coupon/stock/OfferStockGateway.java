package com.sayohno.marketing.coupon.stock;

public interface OfferStockGateway {
    StockDecision tryAcquire(long templateId, long userId, int limit, int dbStock, long ttlSeconds, long claimRequestId);

    /**
     * @return 1 已补偿并删除预扣标记；0 预扣标记已不存在，不能再次加库存
     */
    int compensate(long templateId, long userId, int claimSeq, long claimRequestId);

    Integer readHold(long claimRequestId);

    default Integer readHold(long templateId, long claimRequestId) {
        return readHold(claimRequestId);
    }

    void releaseHold(long claimRequestId);

    default void releaseHold(long templateId, long claimRequestId) {
        releaseHold(claimRequestId);
    }

    void increaseIfPresent(long templateId, int delta);

    /**
     * 仅当模板库存缓存已存在时原子扣减，用于模板划拨库存到活动后同步更新模板直领缓存。
     */
    default void decreaseIfPresent(long templateId, int delta) {
    }

    StockDecision tryAcquireAllocation(long inventoryId, long templateId, long userId, int allocationLimit,
                                       int templateLimit, int dbRemaining, long ttlSeconds, long claimRequestId);

    StockDecision tryAcquireAllocationByKey(long inventoryId, long templateId, long userId, int allocationLimit,
                                            int templateLimit, int dbRemaining, long ttlSeconds, String claimKey);

    int compensateAllocation(long inventoryId, long templateId, long userId, int templateCount, int allocCount, long claimRequestId);

    int compensateAllocationByKey(long inventoryId, long templateId, long userId, int templateCount, int allocCount, String claimKey);

    HoldMark readAllocationHold(long inventoryId, long claimRequestId);

    default HoldMark readAllocationHold(long templateId, long inventoryId, long claimRequestId) {
        return readAllocationHold(inventoryId, claimRequestId);
    }

    void releaseAllocationHold(long inventoryId, long claimRequestId);

    default void releaseAllocationHold(long templateId, long inventoryId, long claimRequestId) {
        releaseAllocationHold(inventoryId, claimRequestId);
    }

    void releaseAllocationHoldByKey(long inventoryId, String claimKey);

    default void releaseAllocationHoldByKey(long templateId, long inventoryId, String claimKey) {
        releaseAllocationHoldByKey(inventoryId, claimKey);
    }

    void increaseAllocationIfPresent(long inventoryId, int delta);

    default void increaseAllocationIfPresent(long templateId, long inventoryId, int delta) {
        increaseAllocationIfPresent(inventoryId, delta);
    }

    void decreaseAllocationIfPresent(long inventoryId, int delta);

    default void decreaseAllocationIfPresent(long templateId, long inventoryId, int delta) {
        decreaseAllocationIfPresent(inventoryId, delta);
    }

    void deleteAllocation(long inventoryId);

    default void deleteAllocation(long templateId, long inventoryId) {
        deleteAllocation(inventoryId);
    }
}
