package com.sayohno.marketing.campaign.service;

import com.sayohno.marketing.common.coupon.ClaimAttribution;
import com.sayohno.marketing.common.coupon.VoucherLifecycleHook;
import org.springframework.stereotype.Component;

/**
 * 优惠券生命周期 SPI 的活动域实现（3A 级联瘦身 + 资格缓存联动 + 新客占位释放）：
 * 1. onVoucherIssued：补录极端溢出或快于刷盘的 campaign_visit，幂等落库 campaign_claim_intent 与 CLAIM 转化，并失效新客/会员资格缓存与新客占位锁；
 * 2. onClaimTerminalFailed：CAS 释放新客占位锁；
 * 3. onVoucherRedeemedOrRefunded：核销/退款提交后失效用户资格缓存；
 * 注：onInventoryChanged 已由 CampaignService 实现，此处不重复覆写以免重复广播失效。
 */
@Component
public class CampaignVoucherLifecycleHook implements VoucherLifecycleHook {
    private final CampaignClaimService claimService;
    private final CampaignVisitRecorder visitRecorder;
    private final CampaignEligibilityCache eligibilityCache;

    public CampaignVoucherLifecycleHook(CampaignClaimService claimService,
                                        CampaignVisitRecorder visitRecorder,
                                        CampaignEligibilityCache eligibilityCache) {
        this.claimService = claimService;
        this.visitRecorder = visitRecorder;
        this.eligibilityCache = eligibilityCache;
    }

    @Override
    public void onVoucherIssued(long userId,
                                long merchantId,
                                long planId,
                                long inventoryId,
                                long voucherId,
                                String requestId,
                                ClaimAttribution attribution) {
        if (attribution != null && attribution.activityId() != null) {
            if (attribution.visitId() != null && attribution.visitId() > 0) {
                visitRecorder.backfillVisitIfAbsent(
                        attribution.visitId(),
                        attribution.activityId(),
                        attribution.channelId(),
                        attribution.visitorId(),
                        userId,
                        attribution.visitedAt(),
                        attribution.visitExpireAt()
                );
            }
            claimService.recordIssuedAttribution(userId, planId, inventoryId, voucherId, requestId, attribution);
        }
        eligibilityCache.onVoucherIssued(merchantId, userId);
    }

    @Override
    public void onClaimTerminalFailed(long userId,
                                      long merchantId,
                                      long planId,
                                      long inventoryId,
                                      String requestId,
                                      ClaimAttribution attribution) {
        eligibilityCache.releaseNewCustomerLock(
                merchantId, userId, CampaignEligibilityCache.lockToken(planId, inventoryId, requestId));
    }

    @Override
    public void onVoucherRedeemedOrRefunded(long userId,
                                            long merchantId,
                                            String eventType,
                                            long voucherId,
                                            Long settlementId) {
        eligibilityCache.invalidateUser(merchantId, userId);
    }
}
