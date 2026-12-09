package com.sayohno.marketing.coupon.service;

import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.mapper.IssuedVoucherMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryCommandMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfferInventoryServiceTest {

    @AfterEach
    void cleanupTx() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void freezeUsesRowLockAndSyncsRedisOnlyAfterCommit() {
        OfferInventoryMapper allocationMapper = mock(OfferInventoryMapper.class);
        OfferInventoryCommandMapper commandMapper = mock(OfferInventoryCommandMapper.class);
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);
        IssuedVoucherMapper userMapper = mock(IssuedVoucherMapper.class);
        OfferPlanService templateService = mock(OfferPlanService.class);
        OfferStockGateway stockGateway = mock(OfferStockGateway.class);
        ObjectProvider<StringRedisTemplate> redis = mock(ObjectProvider.class);

        OfferInventoryService service = new OfferInventoryService(
                allocationMapper, commandMapper, templateMapper, userMapper, templateService, stockGateway, redis);

        OfferInventory open = new OfferInventory();
        open.setId(501L);
        open.setPlanId(88L);
        open.setQuantity(10);
        open.setClaimedCount(3);
        open.setStatus(InventoryStatus.OPEN);

        OfferInventory frozen = new OfferInventory();
        frozen.setId(501L);
        frozen.setPlanId(88L);
        frozen.setQuantity(3);
        frozen.setClaimedCount(3);
        frozen.setStatus(InventoryStatus.FROZEN);

        when(allocationMapper.selectByIdForUpdate(501L)).thenReturn(open);
        when(allocationMapper.freeze(eq(501L), any())).thenReturn(1);
        when(allocationMapper.selectById(501L)).thenReturn(frozen);

        // 模拟活跃数据库事务：在事务提交前绝不应触发 Redis 变更
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        service.freeze(501L);

        verify(allocationMapper).selectByIdForUpdate(501L);
        verify(templateMapper).returnUnallocated(eq(88L), eq(7), any());
        verify(stockGateway, never()).deleteAllocation(anyLong(), anyLong());
        verify(stockGateway, never()).increaseIfPresent(anyLong(), anyInt());

        // 触发事务 afterCommit 后才同步删除投放缓存并回补模板直领缓存
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        verify(stockGateway).deleteAllocation(88L, 501L);
        verify(stockGateway).increaseIfPresent(88L, 7);
    }

    @Test
    @SuppressWarnings("unchecked")
    void allocateSyncsTemplateRedisStockAfterCommitAndSkipsOnRollback() {
        OfferInventoryMapper allocationMapper = mock(OfferInventoryMapper.class);
        OfferInventoryCommandMapper commandMapper = mock(OfferInventoryCommandMapper.class);
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);
        IssuedVoucherMapper userMapper = mock(IssuedVoucherMapper.class);
        OfferPlanService templateService = mock(OfferPlanService.class);
        OfferStockGateway stockGateway = mock(OfferStockGateway.class);
        ObjectProvider<StringRedisTemplate> redis = mock(ObjectProvider.class);

        OfferInventoryService service = new OfferInventoryService(
                allocationMapper, commandMapper, templateMapper, userMapper, templateService, stockGateway, redis);

        OfferPlan plan = new OfferPlan();
        plan.setId(88L);
        plan.setMerchantId(1L);
        plan.setClaimPolicy("{\"maxClaimsPerUser\":2}");
        when(templateService.requireOwned(88L)).thenReturn(plan);
        when(allocationMapper.selectOne(any())).thenReturn(null);
        when(templateMapper.decrementStock(eq(88L), eq(6), any())).thenReturn(1);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        service.allocate(88L, 6, 1, "idem-1");
        verify(stockGateway, never()).decreaseIfPresent(anyLong(), anyInt());

        // 模拟事务提交后执行同步扣减模板直领缓存
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        verify(stockGateway).decreaseIfPresent(88L, 6);
    }
}
