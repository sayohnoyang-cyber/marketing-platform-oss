package com.sayohno.marketing.coupon.service;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.lock.DistributedLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 优惠券生命周期定时维护任务：
 * 1. 自动释放超时未核销的 HELD 锁券（回到 AVAILABLE 或 EXPIRED）；
 * 2. 批量将已过有效期的 AVAILABLE 券刷新为 EXPIRED。
 */
@Component
public class VoucherLifecycleScheduler {
    private static final String LOCK_NAME = "coupon:voucher-lifecycle";
    private static final Duration LOCK_TTL = Duration.ofSeconds(45);

    private final VoucherRedemptionService redemptionService;
    private final MarketingProperties properties;
    private final ObjectProvider<DistributedLock> lockProvider;

    public VoucherLifecycleScheduler(VoucherRedemptionService redemptionService,
                                     MarketingProperties properties,
                                     ObjectProvider<DistributedLock> lockProvider) {
        this.redemptionService = redemptionService;
        this.properties = properties;
        this.lockProvider = lockProvider;
    }

    @Scheduled(fixedDelayString = "${VOUCHER_LIFECYCLE_DELAY:60000}")
    public void maintain() {
        if (!properties.getOffer().isVoucherLifecycleScanEnabled()) {
            return;
        }
        Runnable task = () -> {
            redemptionService.releaseExpiredHolds(properties.getOffer().getHoldTimeout());
            redemptionService.expireOverdueVouchers();
        };
        DistributedLock lock = lockProvider == null ? null : lockProvider.getIfAvailable();
        if (lock != null) {
            lock.tryExecute(LOCK_NAME, LOCK_TTL, task);
        } else {
            task.run();
        }
    }
}
