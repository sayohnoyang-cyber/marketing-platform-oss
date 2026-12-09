package com.sayohno.marketing.coupon.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.outbox.InboxGuard;
import com.sayohno.marketing.common.outbox.OutboxEvent;
import com.sayohno.marketing.common.outbox.OutboxStore;
import com.sayohno.marketing.coupon.dao.entity.ClaimTicket;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.mapper.ClaimTicketMapper;
import com.sayohno.marketing.coupon.dao.mapper.IssuedVoucherMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.enums.ClaimTicketStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.mq.VoucherEventHandler;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VoucherAsyncClaimBoundaryTest {

    @Test
    void eventHandlerRunsCompleteAsyncClaimOutsideInboxGuardTransaction() {
        InboxGuard inboxGuard = mock(InboxGuard.class);
        VoucherClaimService claimService = mock(VoucherClaimService.class);
        VoucherEventHandler handler = new VoucherEventHandler(inboxGuard, claimService, new ObjectMapper());

        OutboxEvent event = new OutboxEvent();
        event.setEventId("evt-1");
        event.setEventType(VoucherClaimService.ASYNC_CLAIM_EVENT);
        event.setPayload("{\"requestRowId\":101,\"token\":\"tok-1\"}");

        handler.handle(event);

        // 先在 InboxGuard 事务外执行 completeAsyncClaim，再登记消费幂等记录
        InOrder order = inOrder(claimService, inboxGuard);
        order.verify(claimService).completeAsyncClaim(101L, "tok-1");
        order.verify(inboxGuard).once(eq("coupon-event"), eq(event), any());
    }

    @Test
    void completeAsyncClaimCommitsRequiresNewTransactionBeforeReleasingHold() {
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);
        IssuedVoucherMapper userMapper = mock(IssuedVoucherMapper.class);
        ClaimTicketMapper requestMapper = mock(ClaimTicketMapper.class);
        OfferInventoryMapper allocationMapper = mock(OfferInventoryMapper.class);
        OfferStockGateway stockGateway = mock(OfferStockGateway.class);
        OutboxStore outboxStore = mock(OutboxStore.class);
        RecordingTxManager txManager = new RecordingTxManager();

        VoucherClaimService service = new VoucherClaimService(
                templateMapper, userMapper, requestMapper, allocationMapper,
                stockGateway, outboxStore, new MarketingProperties(), txManager);

        ClaimTicket ticket = reservedTicket(101L, 88L, 501L, 7L, "tok-1");
        OfferPlan plan = openPlan(88L);
        OfferInventory inventory = openInventory(501L, 88L);

        when(requestMapper.selectById(101L)).thenReturn(ticket);
        when(templateMapper.selectById(88L)).thenReturn(plan);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(allocationMapper.selectById(501L)).thenReturn(inventory);
        when(allocationMapper.claimOne(eq(501L), any())).thenReturn(1);
        doAnswer(inv -> {
            com.sayohno.marketing.coupon.dao.entity.IssuedVoucher v = inv.getArgument(0);
            v.setId(9001L);
            return 1;
        }).when(userMapper).insert(any(com.sayohno.marketing.coupon.dao.entity.IssuedVoucher.class));
        doAnswer(inv -> {
            txManager.events.add("RELEASE_HOLD");
            return null;
        }).when(stockGateway).releaseAllocationHold(88L, 501L, 101L);

        service.completeAsyncClaim(101L, "tok-1");

        // 校验使用了 REQUIRES_NEW 传播行为，且 COMMIT 严格先于 RELEASE_HOLD
        assertEquals(List.of(TransactionDefinition.PROPAGATION_REQUIRES_NEW), txManager.propagations);
        int commitIdx = txManager.events.indexOf("COMMIT");
        int releaseIdx = txManager.events.indexOf("RELEASE_HOLD");
        assertTrue(commitIdx >= 0 && releaseIdx > commitIdx, "必须先提交数据库事务再释放 Redis Hold: " + txManager.events);
    }

    @Test
    void completeAsyncClaimCompensatesAndPersistsFailedInSeparateRequiresNewTransaction() {
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);
        IssuedVoucherMapper userMapper = mock(IssuedVoucherMapper.class);
        ClaimTicketMapper requestMapper = mock(ClaimTicketMapper.class);
        OfferInventoryMapper allocationMapper = mock(OfferInventoryMapper.class);
        OfferStockGateway stockGateway = mock(OfferStockGateway.class);
        OutboxStore outboxStore = mock(OutboxStore.class);
        RecordingTxManager txManager = new RecordingTxManager();

        VoucherClaimService service = new VoucherClaimService(
                templateMapper, userMapper, requestMapper, allocationMapper,
                stockGateway, outboxStore, new MarketingProperties(), txManager);

        ClaimTicket ticket = reservedTicket(102L, 88L, 501L, 7L, "tok-2");
        OfferPlan plan = openPlan(88L);
        OfferInventory inventory = openInventory(501L, 88L);

        when(requestMapper.selectById(102L)).thenReturn(ticket);
        when(templateMapper.selectById(88L)).thenReturn(plan);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(allocationMapper.selectById(501L)).thenReturn(inventory);
        // 模拟数据库投放库存扣减失败，触发 commit 抛异常回滚
        when(allocationMapper.claimOne(eq(501L), any())).thenReturn(0);
        when(stockGateway.compensateAllocation(501L, 88L, 7L, 1, 1, 102L)).thenAnswer(inv -> {
            txManager.events.add("COMPENSATE_REDIS");
            return 1;
        });
        when(requestMapper.markFailed(eq(102L), eq("tok-2"), any())).thenAnswer(inv -> {
            txManager.events.add("MARK_FAILED");
            return 1;
        });

        service.completeAsyncClaim(102L, "tok-2");

        verify(stockGateway).compensateAllocation(501L, 88L, 7L, 1, 1, 102L);
        verify(requestMapper).markFailed(eq(102L), eq("tok-2"), any());
        // 第一笔 REQUIRES_NEW 事务回滚，随后补偿 Redis，再开启第二笔 REQUIRES_NEW 事务独立提交 MARK_FAILED
        assertEquals(List.of(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        ), txManager.propagations);
        assertEquals(List.of("BEGIN", "ROLLBACK", "COMPENSATE_REDIS", "BEGIN", "MARK_FAILED", "COMMIT"), txManager.events);
    }

    private static ClaimTicket reservedTicket(long id, long planId, long inventoryId, long userId, String token) {
        ClaimTicket ticket = new ClaimTicket();
        ticket.setId(id);
        ticket.setPlanId(planId);
        ticket.setInventoryId(inventoryId);
        ticket.setUserId(userId);
        ticket.setClaimSeq(1);
        ticket.setAllocReceiveCount(1);
        ticket.setIssuerScope(IssuerScope.MERCHANT);
        ticket.setReservationToken(token);
        ticket.setStatus(ClaimTicketStatus.RESERVED);
        return ticket;
    }

    private static OfferPlan openPlan(long planId) {
        OfferPlan plan = new OfferPlan();
        plan.setId(planId);
        plan.setClaimPolicy("{\"maxClaimsPerUser\":2}");
        plan.setBenefitPolicy("{\"capAmount\":\"5.00\",\"validityPeriodHours\":24}");
        plan.setUsableUntil(LocalDateTime.now().plusDays(1));
        return plan;
    }

    private static OfferInventory openInventory(long id, long planId) {
        OfferInventory inventory = new OfferInventory();
        inventory.setId(id);
        inventory.setPlanId(planId);
        inventory.setMaxClaimsPerUser(2);
        return inventory;
    }

    private static final class RecordingTxManager extends AbstractPlatformTransactionManager {
        final List<Integer> propagations = new ArrayList<>();
        final List<String> events = new ArrayList<>();

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            propagations.add(definition.getPropagationBehavior());
            events.add("BEGIN");
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            events.add("COMMIT");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            events.add("ROLLBACK");
        }
    }
}
