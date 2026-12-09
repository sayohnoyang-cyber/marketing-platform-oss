package com.sayohno.marketing.coupon.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import com.sayohno.marketing.coupon.dao.entity.OfferInventoryCommand;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryCommandMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.dao.mapper.IssuedVoucherMapper;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
public class OfferInventoryService {
    private static final Logger log = LoggerFactory.getLogger(OfferInventoryService.class);
    private final OfferInventoryMapper allocationMapper;
    private final OfferInventoryCommandMapper commandMapper;
    private final OfferPlanMapper templateMapper;
    private final IssuedVoucherMapper userMapper;
    private final OfferPlanService templateService;
    private final OfferStockGateway stockGateway;
    private final org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redis;

    public OfferInventoryService(OfferInventoryMapper allocationMapper,
                                   OfferInventoryCommandMapper commandMapper,
                                   OfferPlanMapper templateMapper,
                                   IssuedVoucherMapper userMapper,
                                   OfferPlanService templateService,
                                   OfferStockGateway stockGateway, org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redis) {
        this.allocationMapper = allocationMapper;
        this.commandMapper = commandMapper;
        this.templateMapper = templateMapper;
        this.userMapper = userMapper;
        this.templateService = templateService;
        this.stockGateway = stockGateway;
        this.redis = redis;
    }

    /** Observe only; never initialize or replace the live stock hash. */
    public java.util.Map<String, Object> inspectStock(long inventoryId) {
        var allocation = requireOwned(inventoryId);
        var cache = redis.getIfAvailable();
        if (cache == null) return java.util.Map.of("status", "UNVERIFIED", "detail", "Redis未启用，无法核对库存缓存");
        String raw = cache.opsForValue().get(com.sayohno.marketing.coupon.redis.OfferInventoryKeys.inventory(allocation.getPlanId(), inventoryId));
        if (raw == null) return java.util.Map.of("status", "SKIPPED", "detail", "库存缓存尚未初始化，将由真实领取路径初始化；本次未写库存");
        int remaining = allocation.getQuantity() - allocation.getClaimedCount();
        int cached = Integer.parseInt(raw);
        String status = cached == remaining ? "SUCCEEDED" : cached < remaining && cached >= 0 ? "UNVERIFIED" : "FAILED";
        return java.util.Map.of("status", status, "detail", "数据库剩余=" + remaining + "，缓存剩余=" + cached + (cached < remaining ? "；可能存在在途预扣，需对账复核" : ""));
    }

    @Transactional
    public OfferInventory allocate(long templateId, int quantity, int maxClaimsPerUser, String idempotencyKey) {
        OfferPlan template = requireTemplate(templateId, quantity, maxClaimsPerUser, idempotencyKey);
        OfferInventory existing = allocationMapper.selectOne(Wrappers.<OfferInventory>lambdaQuery()
                .eq(OfferInventory::getMerchantId, template.getMerchantId())
                .eq(OfferInventory::getIdempotencyKey, idempotencyKey.trim()));
        if (existing != null) {
            if (!existing.getPlanId().equals(templateId) || existing.getQuantity() != quantity
                    || existing.getMaxClaimsPerUser() != maxClaimsPerUser) {
                throw new BizException(ErrorCode.CONFLICT, "同一幂等键的投放参数不一致");
            }
            return existing;
        }
        if (templateMapper.decrementStock(templateId, quantity, LocalDateTime.now()) != 1) {
            throw new BizException(ErrorCode.VALIDATION, "可投放数量不足");
        }
        OfferInventory created = new OfferInventory();
        created.setPlanId(templateId);
        created.setMerchantId(template.getMerchantId());
        created.setQuantity(quantity);
        created.setClaimedCount(0);
        created.setMaxClaimsPerUser(maxClaimsPerUser);
        created.setStatus(InventoryStatus.OPEN);
        created.setIdempotencyKey(idempotencyKey.trim());
        try {
            allocationMapper.insert(created);
        } catch (DataIntegrityViolationException exception) {
            throw new BizException(ErrorCode.CONFLICT, "投放请求冲突，请用原幂等键重试");
        }
        // 事务提交后同步扣减模板直领 Redis 库存缓存，避免模板直领与活动投放双重超卖及回滚漂移。
        TransactionAfterCommit.run(() -> stockGateway.decreaseIfPresent(templateId, quantity));
        return created;
    }

    @Transactional
    public OfferInventory adjust(long inventoryId, int targetQuantity, int maxClaimsPerUser, String idempotencyKey,
                                   boolean allowReduce, boolean allowLimitChange) {
        if (targetQuantity < 1 || maxClaimsPerUser < 1 || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new BizException(ErrorCode.VALIDATION, "投放数量、限领和幂等键不合法");
        }
        OfferInventory allocation = requireOwned(inventoryId);
        if (allocation.getStatus() != InventoryStatus.OPEN) {
            throw new BizException(ErrorCode.CONFLICT, "投放已冻结");
        }
        OfferPlan template = templateService.requireOwned(allocation.getPlanId());
        if (maxClaimsPerUser > OfferPolicyRules.maxClaimsPerUser(template.getClaimPolicy())) {
            throw new BizException(ErrorCode.VALIDATION, "本场限领不能高于模板总限领");
        }
        OfferInventoryCommand command = commandMapper.selectOne(Wrappers.<OfferInventoryCommand>lambdaQuery()
                .eq(OfferInventoryCommand::getInventoryId, inventoryId)
                .eq(OfferInventoryCommand::getIdempotencyKey, idempotencyKey.trim()));
        if (command != null && (command.getTargetQuantity() != targetQuantity || command.getMaxClaimsPerUser() != maxClaimsPerUser)) {
            throw new BizException(ErrorCode.CONFLICT, "同一幂等键的投放参数不一致");
        }
        if (command == null) {
            OfferInventoryCommand created = new OfferInventoryCommand();
            created.setInventoryId(inventoryId);
            created.setIdempotencyKey(idempotencyKey.trim());
            created.setTargetQuantity(targetQuantity);
            created.setMaxClaimsPerUser(maxClaimsPerUser);
            try {
                commandMapper.insert(created);
            } catch (DataIntegrityViolationException exception) {
                throw new BizException(ErrorCode.CONFLICT, "投放请求冲突，请用原幂等键重试");
            }
        }
        allocation = allocationMapper.selectById(inventoryId);
        if (maxClaimsPerUser != allocation.getMaxClaimsPerUser()) {
            if (!allowLimitChange) {
                throw new BizException(ErrorCode.CONFLICT, "开场后不能修改每人限领");
            }
            allocation.setMaxClaimsPerUser(maxClaimsPerUser);
            allocationMapper.updateById(allocation);
        }
        int delta = targetQuantity - allocation.getQuantity();
        long planId = allocation.getPlanId();
        if (delta > 0) {
            if (templateMapper.decrementStock(planId, delta, LocalDateTime.now()) != 1) {
                throw new BizException(ErrorCode.VALIDATION, "可投放数量不足");
            }
            if (allocationMapper.addQuantity(inventoryId, delta, allocation.getQuantity(), LocalDateTime.now()) != 1) {
                throw new BizException(ErrorCode.CONFLICT, "投放数量已变化，请重试");
            }
            // 在数据库事务提交后再同步更新模板与投放缓存，避免事务回滚导致 Redis 状态漂移。
            TransactionAfterCommit.run(() -> {
                stockGateway.decreaseIfPresent(planId, delta);
                stockGateway.increaseAllocationIfPresent(planId, inventoryId, delta);
            });
        } else if (delta < 0) {
            if (!allowReduce) {
                throw new BizException(ErrorCode.CONFLICT, "开场后不能减少投放");
            }
            int reduce = -delta;
            if (allocationMapper.reduceQuantity(inventoryId, reduce, allocation.getQuantity(), LocalDateTime.now()) != 1) {
                throw new BizException(ErrorCode.VALIDATION, "减少后的投放不能少于已领取数量");
            }
            templateMapper.returnUnallocated(planId, reduce, LocalDateTime.now());
            // 在数据库事务提交后再同步调减投放缓存并回补模板直领缓存。
            TransactionAfterCommit.run(() -> {
                try {
                    stockGateway.decreaseAllocationIfPresent(planId, inventoryId, reduce);
                } catch (BizException exception) {
                    // 事务已提交，若并发在途预扣导致缓存余额不足，删除投放缓存以便下次按库精准重建。
                    log.warn("投放库存调减后同步扣减缓存冲突，降级清理投放缓存: planId={}, inventoryId={}, reduce={}",
                            planId, inventoryId, reduce, exception);
                    stockGateway.deleteAllocation(planId, inventoryId);
                }
                stockGateway.increaseIfPresent(planId, reduce);
            });
        }
        return allocationMapper.selectById(inventoryId);
    }

    @Transactional
    public OfferInventory freeze(long inventoryId) {
        // 先用行级排他锁锁定 offer_inventory 行，再计算未领数量并归还模板，
        // 防止冻结瞬间并发领券成功导致已领库存被重复归还、凭空增发库存。
        OfferInventory allocation = allocationMapper.selectByIdForUpdate(inventoryId);
        if (allocation == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "投放不存在");
        }
        if (allocation.getStatus() == InventoryStatus.FROZEN) {
            return allocation;
        }
        int unclaimed = Math.max(0, allocation.getQuantity() - allocation.getClaimedCount());
        if (allocationMapper.freeze(inventoryId, LocalDateTime.now()) != 1) {
            return allocationMapper.selectById(inventoryId);
        }
        long planId = allocation.getPlanId();
        if (unclaimed > 0) {
            templateMapper.returnUnallocated(planId, unclaimed, LocalDateTime.now());
        }
        // 事务提交后再清理投放缓存并回补模板直领缓存，避免回滚漂移。
        TransactionAfterCommit.run(() -> {
            stockGateway.deleteAllocation(planId, inventoryId);
            if (unclaimed > 0) {
                stockGateway.increaseIfPresent(planId, unclaimed);
            }
        });
        return allocationMapper.selectById(inventoryId);
    }

    public OfferInventory find(long inventoryId) {
        OfferInventory allocation = allocationMapper.selectById(inventoryId);
        if (allocation == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "投放不存在");
        }
        return allocation;
    }

    public java.util.Map<Long, OfferInventory> findBatch(java.util.Collection<Long> allocationIds) {
        if (allocationIds == null || allocationIds.isEmpty()) {
            return java.util.Map.of();
        }
        return allocationMapper.selectBatchIds(allocationIds).stream()
                .collect(java.util.stream.Collectors.toMap(OfferInventory::getId, a -> a, (a, b) -> a));
    }

    public OfferInventory requireOwned(long inventoryId) {
        OfferInventory allocation = allocationMapper.selectById(inventoryId);
        if (allocation == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "投放不存在");
        }
        templateService.requireOwned(allocation.getPlanId());
        return allocation;
    }

    public int unallocated(long templateId) {
        return templateService.requireOwned(templateId).getInventoryQty();
    }

    public int allocatedQuantity(long templateId) {
        templateService.requireOwned(templateId);
        return allocationMapper.selectList(Wrappers.<OfferInventory>lambdaQuery()
                        .eq(OfferInventory::getPlanId, templateId)).stream()
                .mapToInt(OfferInventory::getQuantity)
                .sum();
    }

    /**
     * 批量聚合填充模板列表的投放剩余量与累计已发张数，仅执行 2 条 GROUP BY 查询以消除分页 N+1。
     */
    public void fillUsageBatch(java.util.List<OfferPlan> templates) {
        if (templates == null || templates.isEmpty()) {
            return;
        }
        java.util.List<Long> planIds = templates.stream()
                .map(OfferPlan::getId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (planIds.isEmpty()) {
            return;
        }
        java.util.Map<Long, OfferInventoryMapper.PlanInventorySummary> inventoryMap = allocationMapper.summarizeByPlanIds(planIds)
                .stream()
                .collect(java.util.stream.Collectors.toMap(
                        OfferInventoryMapper.PlanInventorySummary::getPlanId, s -> s, (a, b) -> a));
        java.util.Map<Long, Integer> directMap = userMapper.countDirectClaimedByPlanIds(planIds)
                .stream()
                .collect(java.util.stream.Collectors.toMap(
                        IssuedVoucherMapper.PlanDirectClaimSummary::getPlanId,
                        s -> s.getDirectCount() == null ? 0 : s.getDirectCount(),
                        (a, b) -> a));
        for (OfferPlan template : templates) {
            OfferInventoryMapper.PlanInventorySummary summary = inventoryMap.get(template.getId());
            int openRemaining = summary == null || summary.getOpenRemaining() == null ? 0 : summary.getOpenRemaining();
            int allocatedClaimed = summary == null || summary.getClaimedTotal() == null ? 0 : summary.getClaimedTotal();
            int directClaimed = directMap.getOrDefault(template.getId(), 0);
            template.setOpenRemaining(openRemaining);
            template.setIssuedCount(allocatedClaimed + directClaimed);
        }
    }

    public void fillUsage(OfferPlan template) {
        java.util.List<OfferInventory> rows = allocationMapper.selectList(Wrappers.<OfferInventory>lambdaQuery()
                .eq(OfferInventory::getPlanId, template.getId()));
        int openRemaining = rows.stream()
                .filter(row -> row.getStatus() == InventoryStatus.OPEN)
                .mapToInt(row -> Math.max(0, row.getQuantity() - row.getClaimedCount()))
                .sum();
        int issued = rows.stream().mapToInt(OfferInventory::getClaimedCount).sum() + directClaimed(template.getId());
        template.setOpenRemaining(openRemaining);
        template.setIssuedCount(issued);
    }

    public int directClaimed(long templateId) {
        templateService.requireOwned(templateId);
        Long count = userMapper.selectCount(Wrappers.<IssuedVoucher>lambdaQuery()
                .eq(IssuedVoucher::getPlanId, templateId)
                .eq(IssuedVoucher::getInventoryId, 0L));
        return count == null ? 0 : count.intValue();
    }

    private OfferPlan requireTemplate(long templateId, int quantity, int maxClaimsPerUser, String idempotencyKey) {
        if (quantity < 1 || maxClaimsPerUser < 1 || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new BizException(ErrorCode.VALIDATION, "投放数量、限领和幂等键不合法");
        }
        OfferPlan template = templateService.requireOwned(templateId);
        if (maxClaimsPerUser > OfferPolicyRules.maxClaimsPerUser(template.getClaimPolicy())) {
            throw new BizException(ErrorCode.VALIDATION, "本场限领不能高于模板总限领");
        }
        return template;
    }
}
