package com.sayohno.marketing.campaign.service;

import com.sayohno.marketing.campaign.dao.mapper.CampaignChannelMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignClaimIntentMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignConversionMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignOfferMapper;
import com.sayohno.marketing.campaign.web.dto.ClaimTicketView;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.outbox.OutboxStore;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 CampaignClaimService 在新客领取活动下对 120s 新客在途锁（newlock）的释放与保留边界。
 */
class CampaignClaimServiceNewLockTest {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long USER_ID = 1001L;
    private static final long MERCHANT_ID = 10L;
    private static final long ACTIVITY_ID = 2001L;
    private static final long PLAN_ID = 3001L;
    private static final long INVENTORY_ID = 4001L;
    private static final String CREDENTIAL = "cred-valid";
    private static final String REQUEST_ID = "req-idempotent-1";

    private CampaignEntryService entryService;
    private VoucherClaimService voucherClaimService;
    private CampaignEligibilityCache eligibilityCache;
    private CampaignClaimService campaignClaimService;
    private String expectedLockToken;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-23T02:00:00Z"), SHANGHAI);
        LocalDateTime now = LocalDateTime.now(clock);

        CampaignService campaignService = mock(CampaignService.class);
        entryService = mock(CampaignEntryService.class);
        CampaignChannelMapper channelMapper = mock(CampaignChannelMapper.class);
        CampaignOfferMapper offerMapper = mock(CampaignOfferMapper.class);
        CampaignClaimIntentMapper intentMapper = mock(CampaignClaimIntentMapper.class);
        CampaignConversionMapper conversionMapper = mock(CampaignConversionMapper.class);
        voucherClaimService = mock(VoucherClaimService.class);
        CampaignRateLimitService rateLimits = mock(CampaignRateLimitService.class);
        OutboxStore outboxStore = mock(OutboxStore.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        eligibilityCache = mock(CampaignEligibilityCache.class);

        campaignClaimService = new CampaignClaimService(
                campaignService, entryService, channelMapper, offerMapper,
                intentMapper, conversionMapper, voucherClaimService, rateLimits,
                outboxStore, txManager, clock, eligibilityCache, new MarketingProperties(), null);

        CampaignEntryService.VerifiedVisit visit = new CampaignEntryService.VerifiedVisit(
                9001L, ACTIVITY_ID, null, "visitor-1", USER_ID, now.minusMinutes(1), now.plusMinutes(29));
        CampaignPageCache.PageSnapshot snapshot = new CampaignPageCache.PageSnapshot(
                ACTIVITY_ID, MERCHANT_ID, "新客专场", "新客领取活动", 1, 1,
                now.minusHours(2), now.minusHours(1), now.plusHours(2),
                null, 1, 0,
                PLAN_ID, INVENTORY_ID, 100, 0, 1,
                Map.of(), Map.of(),
                OfferPlanStatus.OPEN, now.minusDays(1), now.plusDays(1), 1, IssuerScope.MERCHANT, InventoryStatus.OPEN);

        expectedLockToken = CampaignEligibilityCache.lockToken(PLAN_ID, INVENTORY_ID, REQUEST_ID);
        when(entryService.verifyCredential(ACTIVITY_ID, CREDENTIAL, USER_ID)).thenReturn(visit);
        when(entryService.loadActivitySnapshot(ACTIVITY_ID)).thenReturn(snapshot);
        when(entryService.eligibilityFailure("新客领取活动", MERCHANT_ID, USER_ID)).thenReturn(null);
        when(eligibilityCache.tryAcquireNewCustomerLock(MERCHANT_ID, USER_ID, expectedLockToken)).thenReturn(true);
    }

    @Test
    void claimAsyncReleasesNewLockWhenIdempotentReplayReturnsTerminalSuccessOrFailed() {
        // 幂等重放直接返回 FAILED 终态 -> 必须立即 CAS 释放 newlock，防止 120s 锁死用户新客重试
        when(voucherClaimService.claimAllocationAsync(
                eq(USER_ID), eq(PLAN_ID), eq(INVENTORY_ID), eq(IssuerScope.MERCHANT), eq(REQUEST_ID), any(), any()))
                .thenReturn(new VoucherClaimService.ClaimReceipt(REQUEST_ID, "FAILED", null, null, "库存不足"));

        ClaimTicketView failedView = campaignClaimService.claimAsync(USER_ID, ACTIVITY_ID, PLAN_ID, REQUEST_ID, CREDENTIAL);
        assertEquals("FAILED", failedView.status());
        verify(eligibilityCache, times(1)).releaseNewCustomerLock(MERCHANT_ID, USER_ID, expectedLockToken);

        // 幂等重放直接返回 SUCCESS 终态 -> 同样立即释放 newlock
        IssuedVoucher voucher = new IssuedVoucher();
        voucher.setId(7001L);
        when(voucherClaimService.claimAllocationAsync(
                eq(USER_ID), eq(PLAN_ID), eq(INVENTORY_ID), eq(IssuerScope.MERCHANT), eq(REQUEST_ID), any(), any()))
                .thenReturn(new VoucherClaimService.ClaimReceipt(REQUEST_ID, "SUCCESS", 7001L, voucher, null));

        ClaimTicketView successView = campaignClaimService.claimAsync(USER_ID, ACTIVITY_ID, PLAN_ID, REQUEST_ID, CREDENTIAL);
        assertEquals("SUCCESS", successView.status());
        verify(eligibilityCache, times(2)).releaseNewCustomerLock(MERCHANT_ID, USER_ID, expectedLockToken);
    }

    @Test
    void claimAsyncRetainsNewLockWhileQueuedInReservedOrPendingState() {
        when(voucherClaimService.claimAllocationAsync(
                eq(USER_ID), eq(PLAN_ID), eq(INVENTORY_ID), eq(IssuerScope.MERCHANT), eq(REQUEST_ID), any(), any()))
                .thenReturn(new VoucherClaimService.ClaimReceipt(REQUEST_ID, "RESERVED", null, null, null));

        ClaimTicketView view = campaignClaimService.claimAsync(USER_ID, ACTIVITY_ID, PLAN_ID, REQUEST_ID, CREDENTIAL);
        assertEquals("RESERVED", view.status());
        verify(eligibilityCache, never()).releaseNewCustomerLock(MERCHANT_ID, USER_ID, expectedLockToken);
    }

    @Test
    void claimSyncReleasesNewLockOnReturnAndBizExceptionButRetainsOnUnknownRuntimeException() {
        // 正常返回（含幂等重放直接返回历史券）-> 兜底释放 newlock
        IssuedVoucher voucher = new IssuedVoucher();
        voucher.setId(8001L);
        when(voucherClaimService.claimAllocation(
                eq(USER_ID), eq(PLAN_ID), eq(INVENTORY_ID), eq(IssuerScope.MERCHANT), eq(REQUEST_ID), any(), any()))
                .thenReturn(voucher);

        IssuedVoucher returned = campaignClaimService.claim(USER_ID, ACTIVITY_ID, PLAN_ID, REQUEST_ID, CREDENTIAL);
        assertEquals(8001L, returned.getId());
        verify(eligibilityCache, times(1)).releaseNewCustomerLock(MERCHANT_ID, USER_ID, expectedLockToken);

        // 明确业务失败（BizException）-> 立即释放 newlock
        when(voucherClaimService.claimAllocation(
                eq(USER_ID), eq(PLAN_ID), eq(INVENTORY_ID), eq(IssuerScope.MERCHANT), eq(REQUEST_ID), any(), any()))
                .thenThrow(new BizException(ErrorCode.CONFLICT, "已领完"));

        assertThrows(BizException.class,
                () -> campaignClaimService.claim(USER_ID, ACTIVITY_ID, PLAN_ID, REQUEST_ID, CREDENTIAL));
        verify(eligibilityCache, times(2)).releaseNewCustomerLock(MERCHANT_ID, USER_ID, expectedLockToken);

        // 未知运行时异常（如 DB 提交结果未知）-> 不提前释放 newlock，交由终态裁决
        when(voucherClaimService.claimAllocation(
                eq(USER_ID), eq(PLAN_ID), eq(INVENTORY_ID), eq(IssuerScope.MERCHANT), eq(REQUEST_ID), any(), any()))
                .thenThrow(new IllegalStateException("db commit outcome unknown"));

        assertThrows(IllegalStateException.class,
                () -> campaignClaimService.claim(USER_ID, ACTIVITY_ID, PLAN_ID, REQUEST_ID, CREDENTIAL));
        verify(eligibilityCache, times(2)).releaseNewCustomerLock(MERCHANT_ID, USER_ID, expectedLockToken);
    }
}
