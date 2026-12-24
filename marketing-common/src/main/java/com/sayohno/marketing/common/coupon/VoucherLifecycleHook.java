package com.sayohno.marketing.common.coupon;

/**
 * 优惠券生命周期跨模块后置钩子（SPI）：
 * 由 marketing-campaign 等上游业务域按需实现，marketing-coupon 通过 ObjectProvider 回调，
 * 维持单向模块依赖并统一收口归因落库、人群资格缓存失效、新客占位释放与投放缓存失效。
 */
public interface VoucherLifecycleHook {

    /**
     * 优惠券成功落库提交后触发（含同步/异步/批量发券）。
     */
    default void onVoucherIssued(long userId,
                                 long merchantId,
                                 long planId,
                                 long inventoryId,
                                 long voucherId,
                                 String requestId,
                                 ClaimAttribution attribution) {
    }

    /**
     * 领券明确终态失败或超时判死释放后触发（用于释放新客占位锁等联动资源）。
     */
    default void onClaimTerminalFailed(long userId,
                                       long merchantId,
                                       long planId,
                                       long inventoryId,
                                       String requestId,
                                       ClaimAttribution attribution) {
    }

    /**
     * 优惠券核销或退款提交后触发（用于联动失效会员资格缓存等）。
     */
    default void onVoucherRedeemedOrRefunded(long userId,
                                             long merchantId,
                                             String eventType,
                                             long voucherId,
                                             Long settlementId) {
    }

    /**
     * 活动投放库存调整或冻结提交后触发（用于联动失效活动页快照缓存）。
     */
    default void onInventoryChanged(long inventoryId, long planId) {
    }
}
