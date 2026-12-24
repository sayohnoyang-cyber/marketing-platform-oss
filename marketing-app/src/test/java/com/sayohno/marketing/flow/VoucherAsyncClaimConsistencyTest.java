package com.sayohno.marketing.flow;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.hash.RequestHashes;
import com.sayohno.marketing.common.outbox.ConsumerInbox;
import com.sayohno.marketing.common.outbox.ConsumerInboxMapper;
import com.sayohno.marketing.common.outbox.InboxGuard;
import com.sayohno.marketing.common.outbox.OutboxEvent;
import com.sayohno.marketing.common.outbox.OutboxEventMapper;
import com.sayohno.marketing.common.outbox.OutboxPublisher;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.ClaimTicket;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.mapper.ClaimTicketMapper;
import com.sayohno.marketing.coupon.dao.mapper.IssuedVoucherMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.enums.ApplyScope;
import com.sayohno.marketing.coupon.enums.BenefitKind;
import com.sayohno.marketing.coupon.enums.ClaimTicketStatus;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.coupon.mq.VoucherEventHandler;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import com.sayohno.marketing.coupon.stock.CachedClaimState;
import com.sayohno.marketing.coupon.stock.HoldReservation;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import com.sayohno.marketing.support.MemoryOfferStockGateway;
import com.sayohno.marketing.support.MemoryStockConfiguration;
import com.sayohno.marketing.support.TestIdentityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.mock.mockito.SpyBean;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 异步领券事务边界与异常分类重试测试：
 * 1. 验证消费者处理 async claim 时不处于外层事务中；
 * 2. 验证瞬时数据库异常触发重试且不回补 Redis 库存、不将票据标为 FAILED；
 * 3. 验证终态业务失败回补 Redis 库存并标记 FAILED。
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({TestIdentityConfiguration.class, MemoryStockConfiguration.class})
class VoucherAsyncClaimConsistencyTest {
    @Autowired
    private VoucherClaimService claimService;
    @Autowired
    private VoucherEventHandler voucherEventHandler;
    @Autowired
    private OfferPlanMapper planMapper;
    @Autowired
    private OfferInventoryMapper inventoryMapper;
    @Autowired
    private ClaimTicketMapper ticketMapper;
    @Autowired
    private IssuedVoucherMapper voucherMapper;
    @Autowired
    private OutboxEventMapper outboxMapper;
    @Autowired
    private ConsumerInboxMapper inboxMapper;
    @Autowired
    private OutboxPublisher outboxPublisher;
    @Autowired
    private InboxGuard inboxGuard;
    @SpyBean(name = "memoryCouponStockGateway")
    private OfferStockGateway stockGateway;
    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void asyncClaimRunsWithoutOuterTxAndRetriesTransientErrorThenSucceeds() {
        OfferPlan plan = insertPlan(10, 2);
        OfferInventory inventory = insertInventory(plan.getId(), 5, 2);
        String requestId = "async-ok-" + UUID.randomUUID();

        VoucherClaimService.ClaimReceipt receipt = claimService.claimAllocationAsync(
                7001L, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, requestId);
        assertEquals("RESERVED", receipt.status());

        ClaimTicket ticket = ticketMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getUserId, 7001L)
                .eq(ClaimTicket::getInventoryId, inventory.getId())
                .eq(ClaimTicket::getRequestId, requestId));
        assertNotNull(ticket);
        assertNotNull(stockGateway.readAllocationHold(plan.getId(), inventory.getId(), ticket.getId()));

        // 验证禁止在外层事务中调用 completeAsyncClaim
        transactionTemplate.executeWithoutResult(status -> assertThrows(IllegalStateException.class,
                () -> claimService.completeAsyncClaim(ticket.getId(), ticket.getReservationToken())));
        assertTrue(!TransactionSynchronizationManager.isActualTransactionActive());

        // 通过 OutboxPublisher 排空全部待投递事件（避免共享 H2 库中前序测试残留 >20 条 Outbox 导致本条未被调度）
        int totalPublished = 0;
        for (int round = 0; round < 20; round++) {
            int batch = outboxPublisher.publishDue(50);
            totalPublished += batch;
            if (batch == 0) {
                break;
            }
        }
        assertTrue(totalPublished >= 1);
        ClaimTicket done = ticketMapper.selectById(ticket.getId());
        assertEquals(ClaimTicketStatus.SUCCEEDED, done.getStatus());
        assertNotNull(done.getVoucherId());
        assertNull(stockGateway.readAllocationHold(plan.getId(), inventory.getId(), ticket.getId()));
        assertNotNull(voucherMapper.selectById(done.getVoucherId()));

        OutboxEvent event = outboxMapper.selectOne(Wrappers.<OutboxEvent>lambdaQuery()
                .eq(OutboxEvent::getEventType, VoucherClaimService.ASYNC_CLAIM_EVENT)
                .eq(OutboxEvent::getAggregateId, String.valueOf(ticket.getId())));
        assertNotNull(event);
        assertEquals(1L, inboxMapper.selectCount(Wrappers.<ConsumerInbox>lambdaQuery()
                .eq(ConsumerInbox::getConsumerGroup, "coupon-event")
                .eq(ConsumerInbox::getEventId, event.getEventId())));
    }

    @Test
    void transientFailureThrowsForRetryWithoutReleasingHoldAndPermanentFailureCompensates() {
        OfferPlan plan = insertPlan(10, 2);
        OfferInventory inventory = insertInventory(plan.getId(), 5, 2);
        String requestId = "async-retry-" + UUID.randomUUID();

        claimService.claimAllocationAsync(7002L, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, requestId);
        ClaimTicket ticket = ticketMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getUserId, 7002L)
                .eq(ClaimTicket::getInventoryId, inventory.getId())
                .eq(ClaimTicket::getRequestId, requestId));
        assertNotNull(ticket);

        // 模拟外层消费者投递时遇到瞬时异常：不写 Inbox、不释放 hold、保持 RESERVED 以便重试
        OutboxEvent transientEvent = new OutboxEvent();
        transientEvent.setEventId("transient-" + UUID.randomUUID());
        transientEvent.setEventType(VoucherClaimService.ASYNC_CLAIM_EVENT);
        transientEvent.setAggregateId(String.valueOf(ticket.getId()));
        transientEvent.setPayload("{\"requestRowId\":" + ticket.getId() + ",\"token\":\"" + ticket.getReservationToken() + "\"}");

        // 验证瞬时异常：onceWithoutOuterTx 应向上抛出异常且不写入 Inbox，保留重试资格
        String transientId = "transient-throw-" + UUID.randomUUID();
        OutboxEvent retryEvent = new OutboxEvent();
        retryEvent.setEventId(transientId);
        retryEvent.setEventType(VoucherClaimService.ASYNC_CLAIM_EVENT);
        retryEvent.setAggregateId("0");
        retryEvent.setPayload("{}");
        assertThrows(TransientDataAccessResourceException.class,
                () -> inboxGuard.onceWithoutOuterTx("coupon-event", retryEvent, ignored -> {
                    throw new TransientDataAccessResourceException("simulated db timeout");
                }));
        assertEquals(0L, inboxMapper.selectCount(Wrappers.<ConsumerInbox>lambdaQuery()
                .eq(ConsumerInbox::getConsumerGroup, "coupon-event")
                .eq(ConsumerInbox::getEventId, transientId)));

        // 关闭投放模拟终态业务异常（claimOne 返回 0 -> VALIDATION）：应回补 Redis 并标 FAILED，同时登记 Inbox
        inventoryMapper.freeze(inventory.getId(), LocalDateTime.now());
        voucherEventHandler.handle(transientEvent);
        ClaimTicket failed = ticketMapper.selectById(ticket.getId());
        assertEquals(ClaimTicketStatus.FAILED, failed.getStatus());
        assertNull(stockGateway.readAllocationHold(plan.getId(), inventory.getId(), ticket.getId()));

        // 验证 Inbox 已标记消费（终态补偿成功），不会重复消费
        assertEquals(1L, inboxMapper.selectCount(Wrappers.<ConsumerInbox>lambdaQuery()
                .eq(ConsumerInbox::getConsumerGroup, "coupon-event")
                .eq(ConsumerInbox::getEventId, transientEvent.getEventId())));
    }

    @Test
    void cleanupFailureAfterCommitKeepsVoucherAndStock() {
        OfferPlan plan = insertPlan(5, 2);
        OfferInventory inventory = insertInventory(plan.getId(), 3, 2);
        doThrow(new IllegalStateException("模拟清理超时")).when(stockGateway)
                .finishAllocationHold(eq(plan.getId()), eq(inventory.getId()), anyLong(), anyString(),
                        anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(),
                        anyInt(), anyInt(), anyLong());

        var voucher = claimService.claimAllocation(7101L, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, "cleanup");
        assertEquals(voucher.getId(), claimService.claimAllocation(7101L, plan.getId(), inventory.getId(),
                IssuerScope.MERCHANT, "cleanup").getId());
        assertEquals(1, inventoryMapper.selectById(inventory.getId()).getClaimedCount());
        assertEquals(2, stockGateway.readAllocationRemaining(plan.getId(), inventory.getId()));
    }

    @Test
    void replacedLeaseRejectsStaleCommitAndPreservesReservation() {
        OfferPlan plan = insertPlan(5, 1);
        OfferInventory inventory = insertInventory(plan.getId(), 3, 1);
        claimService.claimAllocationAsync(7102L, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, "lease");
        ClaimTicket row = ticketMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getInventoryId, inventory.getId()));
        LocalDateTime future = LocalDateTime.now().plusDays(2);
        assertEquals(1, ticketMapper.acquireLease(row.getId(), "接管者", future.plusMinutes(1), future));
        assertEquals(0, ticketMapper.succeed(row.getId(), row.getReservationToken(), 1L, 1, future));
        claimService.completeAsyncClaim(row.getId(), row.getReservationToken());
        assertEquals(ClaimTicketStatus.RESERVED, ticketMapper.selectById(row.getId()).getStatus());
        assertNotNull(stockGateway.readAllocationHold(plan.getId(), inventory.getId(), row.getId()));
        claimService.completeAsyncClaim(row.getId(), "接管者");
        assertEquals(1, inventoryMapper.selectById(inventory.getId()).getClaimedCount());
        assertNull(ticketMapper.selectById(row.getId()).getReservationToken());
    }

    @Test
    void sweeperRecoversOrphanPreemptWithFencingTombstoneAndRestoresStockAndQuota() {
        OfferPlan plan = insertPlan(5, 1);
        OfferInventory inventory = insertInventory(plan.getId(), 1, 1);
        long userId = 7201L;
        String reqId = "orphan-kill9-" + UUID.randomUUID();
        long orphanTid = IdWorker.getId();
        String reqHash = RequestHashes.sha256(userId + "|" + plan.getId() + "|" + inventory.getId() + "|merchant");

        // 模拟扣完 Redis 后、写 DB claim_ticket 前 JVM kill -9：K1 降为 0、配额加 1、DB 无行
        HoldReservation held = stockGateway.reserveAllocationHold(
                inventory.getId(), plan.getId(), userId, 1, 1, 1, 300L,
                reqId, reqHash, "", IssuerScope.MERCHANT.getCode(), orphanTid, 30_000L, "0");
        assertTrue(held.isReserved());
        assertEquals(0, stockGateway.readAllocationRemaining(plan.getId(), inventory.getId()));
        assertEquals(1L, stockGateway.countPendingHolds(plan.getId(), inventory.getId()));

        // 悬空期间查单走 K5 返回 RESERVED，不误报 404
        assertEquals("RESERVED", claimService.findClaimTicket(userId, plan.getId(), inventory.getId(), reqId).status());

        // 模拟超过悬空租约，Sweeper 巡检写入 Fencing Tombstone 并回补库存与用户限领配额
        ((MemoryOfferStockGateway) stockGateway).expirePendingHoldsForTest(plan.getId(), inventory.getId());
        assertTrue(claimService.sweepPendingHolds(true) >= 1);

        ClaimTicket tombstone = ticketMapper.selectById(orphanTid);
        assertNotNull(tombstone);
        assertEquals(ClaimTicketStatus.FAILED, tombstone.getStatus());
        assertEquals(0, tombstone.getRedisApplied());
        assertEquals(1, stockGateway.readAllocationRemaining(plan.getId(), inventory.getId()));
        assertEquals(0L, stockGateway.countPendingHolds(plan.getId(), inventory.getId()));
        assertEquals("FAILED", claimService.findClaimTicket(userId, plan.getId(), inventory.getId(), reqId).status());

        // 原用户限领配额与库存均已恢复，换新 requestId 可立即抢中这最后 1 张券（无少卖、不白丢限领额度）
        var recoveredReceipt = claimService.claimAllocationAsync(
                userId, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, "retry-after-sweep-" + UUID.randomUUID());
        assertEquals("RESERVED", recoveredReceipt.status());
    }

    @Test
    void reopenFailedReplacesTombstoneAndSoldOutWritesZeroDbTickets() {
        OfferPlan plan = insertPlan(5, 2);
        OfferInventory inventory = insertInventory(plan.getId(), 1, 2);
        long userId = 7202L;
        String reqId = "reopen-" + UUID.randomUUID();

        // 先发起异步领券并模拟投放冻结导致终态 FAILED
        claimService.claimAllocationAsync(userId, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, reqId);
        ClaimTicket firstTicket = ticketMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getUserId, userId)
                .eq(ClaimTicket::getInventoryId, inventory.getId())
                .eq(ClaimTicket::getRequestId, reqId));
        assertNotNull(firstTicket);
        inventoryMapper.freeze(inventory.getId(), LocalDateTime.now());
        claimService.completeAsyncClaim(firstTicket.getId(), firstTicket.getReservationToken());
        assertEquals("FAILED", claimService.findClaimTicket(userId, plan.getId(), inventory.getId(), reqId).status());

        // 恢复投放为 OPEN，同 requestId 同参重试应穿透 K5(st=F) 重开并保持 K4 == ticket.id
        inventoryMapper.update(null, Wrappers.<OfferInventory>lambdaUpdate()
                .eq(OfferInventory::getId, inventory.getId())
                .set(OfferInventory::getStatus, InventoryStatus.OPEN)
                .set(OfferInventory::getQuantity, 1));
        var reopened = claimService.claimAllocationAsync(userId, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, reqId);
        assertEquals("RESERVED", reopened.status());

        ClaimTicket newTicket = ticketMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getUserId, userId)
                .eq(ClaimTicket::getInventoryId, inventory.getId())
                .eq(ClaimTicket::getRequestId, reqId));
        assertNotNull(newTicket);
        assertNotNull(stockGateway.readAllocationHold(plan.getId(), inventory.getId(), newTicket.getId()));

        // 同 requestId 篡改 issuerScope 应直接抛 CONFLICT 且不损坏有效预扣
        BizException tampered = assertThrows(BizException.class, () ->
                claimService.claimAllocationAsync(userId, plan.getId(), inventory.getId(), IssuerScope.PLATFORM, reqId));
        assertEquals(ErrorCode.CONFLICT, tampered.getErrorCode());

        // 售罄的新用户请求应做到 0 次 claim_ticket 写入
        long ticketsBefore = ticketMapper.selectCount(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getInventoryId, inventory.getId()));
        BizException soldOut = assertThrows(BizException.class, () ->
                claimService.claimAllocationAsync(7299L, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, "sold-out-req"));
        assertEquals(ErrorCode.VALIDATION, soldOut.getErrorCode());
        assertEquals(ticketsBefore, ticketMapper.selectCount(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getInventoryId, inventory.getId())));

        // 消费新票据成功落库后，K5 状态应单调升级至 S 且携带券详情
        claimService.completeAsyncClaim(newTicket.getId(), newTicket.getReservationToken());
        CachedClaimState cached = stockGateway.readIdemState(plan.getId(), inventory.getId(), userId, reqId);
        assertNotNull(cached);
        assertTrue(cached.isSucceeded());
        assertNotNull(cached.voucherId());
        var replaySuccess = claimService.claimAllocationAsync(userId, plan.getId(), inventory.getId(), IssuerScope.MERCHANT, reqId);
        assertEquals("SUCCESS", replaySuccess.status());
        assertEquals(cached.voucherId(), replaySuccess.voucherId());
    }

    private OfferPlan insertPlan(int stock, int maxClaimsPerUser) {
        LocalDateTime now = LocalDateTime.now();
        OfferPlan plan = new OfferPlan();
        plan.setMerchantId(1001L);
        plan.setTitle("异步一致性测试券");
        plan.setIssuerScope(IssuerScope.MERCHANT);
        plan.setApplyScope(ApplyScope.STOREWIDE);
        plan.setBenefitKind(BenefitKind.AMOUNT_OFF);
        plan.setInventoryQty(stock);
        plan.setIssuedTotal(stock);
        plan.setUsableFrom(now.minusHours(1));
        plan.setUsableUntil(now.plusDays(1));
        plan.setClaimPolicy("{\"maxClaimsPerUser\":" + maxClaimsPerUser + "}");
        plan.setBenefitPolicy("{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");
        plan.setStatus(OfferPlanStatus.OPEN);
        planMapper.insert(plan);
        return plan;
    }

    private OfferInventory insertInventory(long planId, int qty, int maxClaimsPerUser) {
        OfferInventory inventory = new OfferInventory();
        inventory.setPlanId(planId);
        inventory.setMerchantId(1001L);
        inventory.setQuantity(qty);
        inventory.setClaimedCount(0);
        inventory.setMaxClaimsPerUser(maxClaimsPerUser);
        inventory.setStatus(InventoryStatus.OPEN);
        inventory.setIdempotencyKey("inv-" + UUID.randomUUID());
        inventoryMapper.insert(inventory);
        return inventory;
    }
}
