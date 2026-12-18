package com.sayohno.marketing.flow;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.campaign.dao.mapper.CampaignMessageMapper;
import com.sayohno.marketing.campaign.service.CampaignFlowService;
import com.sayohno.marketing.campaign.service.CampaignPageCache;
import com.sayohno.marketing.campaign.service.CampaignService;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.context.UserContext;
import com.sayohno.marketing.common.context.UserRole;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.coupon.dao.entity.ClaimTicket;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.entity.VoucherRedemption;
import com.sayohno.marketing.coupon.dao.mapper.ClaimTicketMapper;
import com.sayohno.marketing.coupon.dao.mapper.IssuedVoucherMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryMapper;
import com.sayohno.marketing.coupon.dao.mapper.VoucherRedemptionMapper;
import com.sayohno.marketing.coupon.enums.ApplyScope;
import com.sayohno.marketing.coupon.enums.BenefitKind;
import com.sayohno.marketing.coupon.enums.ClaimTicketStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.RedemptionStatus;
import com.sayohno.marketing.coupon.enums.VoucherStatus;
import com.sayohno.marketing.coupon.service.OfferInventoryService;
import com.sayohno.marketing.coupon.service.OfferPlanService;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import com.sayohno.marketing.coupon.service.VoucherRedemptionService;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import com.sayohno.marketing.identity.service.AuthService;
import com.sayohno.marketing.identity.web.dto.RegisterRequest;
import com.sayohno.marketing.identity.web.dto.RegisterType;
import com.sayohno.marketing.support.MemoryStockConfiguration;
import com.sayohno.marketing.support.TestIdentityConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖第 2 笔提交核心改造：
 * 1. 优惠券并发调减与冻结扣除在途预扣、缓存回源一致性及停发模板禁增库；
 * 2. 优惠券核销/锁券/退款/超时释放/过期状态机闭环；
 * 3. 定向券与活动券防枚举 planId 越权直领、规则校验与模板改版级联失效活动页缓存；
 * 4. 异步抢券失败原因透传、coupon.claim.async 监控口径与列表 N+1 批量汇总。
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({TestIdentityConfiguration.class, MemoryStockConfiguration.class})
class CouponConsistencyAndLifecycleTest {

    @Autowired private AuthService authService;
    @Autowired private OfferPlanService planService;
    @Autowired private OfferInventoryService inventoryService;
    @Autowired private VoucherClaimService claimService;
    @Autowired private VoucherRedemptionService redemptionService;
    @Autowired private OfferStockGateway stockGateway;
    @Autowired private ClaimTicketMapper claimTicketMapper;
    @Autowired private IssuedVoucherMapper issuedVoucherMapper;
    @Autowired private VoucherRedemptionMapper redemptionMapper;
    @Autowired private OfferInventoryMapper inventoryMapper;
    @Autowired private CampaignService campaignService;
    @Autowired private CampaignFlowService flowService;
    @Autowired private CampaignPageCache pageCache;
    @Autowired private CampaignMessageMapper messageMapper;

    @AfterEach
    void cleanup() {
        UserContext.clear();
    }

    private long registerMerchantAndLogin() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        RegisterRequest req = new RegisterRequest();
        req.setUsername("m_" + suffix);
        req.setPassword("password123");
        req.setRegisterType(RegisterType.MERCHANT);
        req.setMerchantName("商家_" + suffix);
        var login = authService.register(req);
        long merchantId = Long.parseLong(login.getMerchantId());
        UserContext.set(CurrentUser.builder()
                .userId(Long.parseLong(login.getUserId()))
                .username(login.getUsername())
                .merchantId(merchantId)
                .storeCode(login.getStoreCode())
                .roles(Set.of(UserRole.USER, UserRole.OWNER))
                .build());
        return merchantId;
    }

    @Test
    void adjustReduceChecksCacheAndInFlightAndFreezeDeductsReservedTickets() {
        registerMerchantAndLogin();
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        OfferPlan plan = planService.create(null, "并发一致性券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":2}", "{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");
        OfferInventory inv = inventoryService.allocate(plan.getId(), 5, 2, "alloc-in-flight");
        assertEquals(5, planService.requireOwned(plan.getId()).getInventoryQty());

        // 发起 2 笔异步领券停留在 RESERVED 状态，此时投放量 5、已落库 0、在途 2、缓存剩余 3
        var receipt1 = claimService.claimAllocationAsync(8001L, plan.getId(), inv.getId(), IssuerScope.MERCHANT, "async-hold-1");
        var receipt2 = claimService.claimAllocationAsync(8002L, plan.getId(), inv.getId(), IssuerScope.MERCHANT, "async-hold-2");
        assertEquals("RESERVED", receipt1.status());
        assertEquals("RESERVED", receipt2.status());

        // 尝试调减到 1（需减 4），超出扣除在途预扣后的可用量 3，应拒绝且 DB 与缓存均保持不变
        assertThrows(BizException.class, () -> inventoryService.adjust(inv.getId(), 1, 2, "adj-too-low", true, true));
        assertEquals(5, inventoryService.find(inv.getId()).getQuantity());
        assertEquals(5, planService.requireOwned(plan.getId()).getInventoryQty());
        assertEquals(3, stockGateway.readAllocationRemaining(plan.getId(), inv.getId()));

        // 调减到 4（减 1）成功，DB 退回 1 到模板库存（5 + 1 = 6），缓存剩余由 3 减为 2
        OfferInventory adjusted = inventoryService.adjust(inv.getId(), 4, 2, "adj-ok", true, true);
        assertEquals(4, adjusted.getQuantity());
        assertEquals(6, planService.requireOwned(plan.getId()).getInventoryQty());
        assertEquals(2, stockGateway.readAllocationRemaining(plan.getId(), inv.getId()));

        // 冻结时总量 4、已落库 0、在途 2，仅退回 2 到模板库存（6 + 2 = 8），不把在途 2 退回导致虚增
        inventoryService.freeze(inv.getId());
        assertEquals(8, planService.requireOwned(plan.getId()).getInventoryQty());
    }

    @Test
    void closedPlanRejectsIncreaseStockAndInvalidBenefitPoliciesAreBlocked() {
        registerMerchantAndLogin();
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);

        assertThrows(BizException.class, () -> planService.create(null, "零面额", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":1}", "{\"capAmount\":\"0\"}"));
        assertThrows(BizException.class, () -> planService.create(null, "负门槛", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF_OVER, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":1}", "{\"minSpend\":\"-1\",\"capAmount\":\"5.00\"}"));
        assertThrows(BizException.class, () -> planService.create(null, "超界折扣", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.PERCENT_OFF, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":1}", "{\"capAmount\":\"10.00\",\"percentOff\":\"1.5\"}"));
        assertThrows(BizException.class, () -> planService.create(null, "非正有效期", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":1}", "{\"capAmount\":\"5.00\",\"validityPeriodHours\":0}"));

        OfferPlan plan = planService.create(null, "可停发券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":1}", "{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");
        planService.terminate(plan.getId());
        assertThrows(BizException.class, () -> planService.increaseStock(plan.getId(), 5));
    }

    @Test
    void voucherLifecycleEnforcesUsableFromPayExpiryRefundExpiryAndScheduledCleanup() {
        registerMerchantAndLogin();
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        OfferPlan plan = planService.create(null, "状态机闭环券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":5}", "{\"minSpend\":\"10.00\",\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");

        // 1. 未到 usableFrom 不可试算或锁券
        IssuedVoucher futureVoucher = claimService.claim(9001L, plan.getId(), IssuerScope.MERCHANT, "lc-1");
        futureVoucher.setUsableFrom(now.plusHours(2));
        issuedVoucherMapper.updateById(futureVoucher);
        assertThrows(BizException.class, () -> redemptionService.quote(9001L, futureVoucher.getId(), new BigDecimal("50.00"), null));
        assertThrows(BizException.class, () -> redemptionService.lock(9001L, futureVoucher.getId(), "ORD-FUTURE", new BigDecimal("50.00"), null));

        // 2. HELD 锁券在过期后不允许核销
        IssuedVoucher expPayVoucher = claimService.claim(9001L, plan.getId(), IssuerScope.MERCHANT, "lc-2");
        redemptionService.lock(9001L, expPayVoucher.getId(), "ORD-EXP-PAY", new BigDecimal("50.00"), null);
        issuedVoucherMapper.update(null, Wrappers.<IssuedVoucher>lambdaUpdate()
                .eq(IssuedVoucher::getId, expPayVoucher.getId())
                .set(IssuedVoucher::getUsableUntil, now.minusMinutes(1)));
        assertThrows(BizException.class, () -> redemptionService.pay(9001L, expPayVoucher.getId(), "ORD-EXP-PAY"));

        // 3. 核销后过期退券：券状态应置为 EXPIRED 而非复活为 AVAILABLE
        IssuedVoucher expRefundVoucher = claimService.claim(9001L, plan.getId(), IssuerScope.MERCHANT, "lc-3");
        redemptionService.redeemDirect(9001L, expRefundVoucher.getId(), "ORD-EXP-REF", new BigDecimal("50.00"), null);
        issuedVoucherMapper.update(null, Wrappers.<IssuedVoucher>lambdaUpdate()
                .eq(IssuedVoucher::getId, expRefundVoucher.getId())
                .set(IssuedVoucher::getUsableUntil, now.minusMinutes(1)));
        redemptionService.refund(9001L, expRefundVoucher.getId(), "ORD-EXP-REF", new BigDecimal("45.00"));
        assertEquals(VoucherStatus.EXPIRED, issuedVoucherMapper.selectById(expRefundVoucher.getId()).getStatus());

        // 4. 超时 HELD 锁券定时释放 & 过期 AVAILABLE 券定时刷新
        IssuedVoucher staleHoldVoucher = claimService.claim(9001L, plan.getId(), IssuerScope.MERCHANT, "lc-4");
        VoucherRedemption staleHold = redemptionService.lock(9001L, staleHoldVoucher.getId(), "ORD-STALE", new BigDecimal("50.00"), null);
        redemptionMapper.update(null, Wrappers.<VoucherRedemption>lambdaUpdate()
                .eq(VoucherRedemption::getId, staleHold.getId())
                .set(VoucherRedemption::getCreateTime, now.minusMinutes(30)));
        assertTrue(redemptionService.releaseExpiredHolds(Duration.ofMinutes(15)) >= 1);
        assertEquals(RedemptionStatus.VOIDED, redemptionMapper.selectById(staleHold.getId()).getStatus());
        assertEquals(VoucherStatus.AVAILABLE, issuedVoucherMapper.selectById(staleHoldVoucher.getId()).getStatus());

        IssuedVoucher overdueAvail = claimService.claim(9001L, plan.getId(), IssuerScope.MERCHANT, "lc-5");
        overdueAvail.setUsableUntil(now.minusMinutes(5));
        issuedVoucherMapper.updateById(overdueAvail);
        assertTrue(redemptionService.expireOverdueVouchers() >= 1);
        assertEquals(VoucherStatus.EXPIRED, issuedVoucherMapper.selectById(overdueAvail.getId()).getStatus());

        // 5. 模板停发后退券：券状态置为 EXPIRED 而非复活为 AVAILABLE
        redemptionService.redeemDirect(9001L, staleHoldVoucher.getId(), "ORD-CLOSED-PLAN", new BigDecimal("50.00"), null);
        planService.terminate(plan.getId());
        redemptionService.refund(9001L, staleHoldVoucher.getId(), "ORD-CLOSED-PLAN", new BigDecimal("45.00"));
        assertEquals(VoucherStatus.EXPIRED, issuedVoucherMapper.selectById(staleHoldVoucher.getId()).getStatus());
    }

    @Test
    void directClaimBlocksPlatformPlanAndTemplateReviseEvictsCampaignPageCache() {
        registerMerchantAndLogin();
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        OfferPlan targeted = planService.create(null, "平台定向发券", IssuerScope.PLATFORM, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 10, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":1}", "{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");
        assertThrows(BizException.class, () -> claimService.claimDirect(9100L, targeted.getId(), "dir-platform-1"));

        OfferPlan activityPlan = planService.create(null, "活动联动券V1", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 20, now.minusDays(1), now.plusDays(5),
                "{\"maxClaimsPerUser\":2}", "{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");
        var activity = campaignService.create("级联失效测试活动", now.minusHours(1), now.minusMinutes(5), now.plusDays(1));
        flowService.saveOffer(activity.getId(), activityPlan.getId(), 5, 1, "cascade-offer", new BigDecimal("100.00"), null);
        campaignService.publish(activity.getId());

        // 首次访问填充落地页缓存
        Map<String, Object> before = flowService.visit(activity.getId(), null, "v-cascade-1");
        assertEquals("活动联动券V1", before.get("couponName"));

        // 修改模板标题应级联失效关联活动页缓存
        planService.revise(activityPlan.getId(), "活动联动券V2", null, null, null, null);
        Map<String, Object> after = flowService.visit(activity.getId(), null, "v-cascade-2");
        assertEquals("活动联动券V2", after.get("couponName"));
    }

    @Test
    void asyncFailureReasonPropagatesAndMessageMonitorCountsAsyncClaimEventsAndBatchUsageMatches() {
        registerMerchantAndLogin();
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        OfferPlan plan1 = planService.create(null, "异步失败透传券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 20, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":1}", "{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");
        OfferPlan plan2 = planService.create(null, "批量统计券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE, null,
                BenefitKind.AMOUNT_OFF, 20, now.minusDays(1), now.plusDays(3),
                "{\"maxClaimsPerUser\":2}", "{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");

        var activity = campaignService.create("异步监控活动", now.minusHours(1), now.minusMinutes(5), now.plusDays(1));
        flowService.saveOffer(activity.getId(), plan1.getId(), 5, 1, "async-mon-offer", new BigDecimal("50.00"), null);
        campaignService.publish(activity.getId());

        Map<String, Object> visit = flowService.visit(activity.getId(), null, "v-async-mon");
        String credential = String.valueOf(visit.get("credential"));
        Map<String, Object> accepted = flowService.claimAsync(9201L, activity.getId(), plan1.getId(), "async-fail-req", credential);
        assertEquals("RESERVED", accepted.get("status"));

        // CampaignMessageMapper 应能统计到 coupon.claim.async 事件
        var sample = messageMapper.sample(activity.getId(), now.minusMinutes(10), now.minusMinutes(5));
        assertTrue(sample.getTotal() >= 1);

        // 模拟落库前投放被冻结，异步消费后 ticket 状态为 FAILED 且透传真实业务失败原因
        ClaimTicket ticket = claimTicketMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getRequestId, "async-fail-req"));
        assertNotNull(ticket);
        inventoryMapper.freeze(ticket.getInventoryId(), LocalDateTime.now());
        claimService.completeAsyncClaim(ticket.getId(), ticket.getReservationToken());

        Map<String, Object> statusView = flowService.claimStatus(9201L, activity.getId(), plan1.getId(), "async-fail-req");
        assertEquals("FAILED", statusView.get("status"));
        assertNotNull(statusView.get("failureReason"));
        assertTrue(String.valueOf(statusView.get("failureReason")).contains("投放库存不足"));

        // 验证 fillUsageBatch 批量统计多张券与单条一致
        claimService.claim(9202L, plan2.getId(), IssuerScope.MERCHANT, "batch-direct-1");
        inventoryService.allocate(plan2.getId(), 4, 2, "batch-alloc-1");
        List<OfferPlan> pageList = List.of(planService.requireOwned(plan1.getId()), planService.requireOwned(plan2.getId()));
        inventoryService.fillUsageBatch(pageList);
        assertEquals(0, pageList.get(0).getOpenRemaining());
        assertEquals(4, pageList.get(1).getOpenRemaining());
        assertEquals(1, pageList.get(1).getIssuedCount());
    }
}
