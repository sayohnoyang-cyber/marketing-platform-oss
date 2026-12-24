package com.sayohno.marketing.coupon.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.coupon.ClaimAttribution;
import com.sayohno.marketing.common.coupon.VoucherLifecycleHook;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.hash.RequestHashes;
import com.sayohno.marketing.common.outbox.OutboxPublisher;
import com.sayohno.marketing.common.outbox.OutboxStore;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.ClaimTicket;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.entity.OfferUserQuota;
import com.sayohno.marketing.coupon.dao.mapper.ClaimTicketMapper;
import com.sayohno.marketing.coupon.dao.mapper.IssuedVoucherMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferInventoryMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferUserQuotaMapper;
import com.sayohno.marketing.coupon.enums.ClaimTicketStatus;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.coupon.enums.VoucherStatus;
import com.sayohno.marketing.coupon.stock.CachedClaimState;
import com.sayohno.marketing.coupon.stock.HoldReservation;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import com.sayohno.marketing.coupon.stock.PendingHoldMember;
import com.sayohno.marketing.coupon.stock.StockDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class VoucherClaimService {
    private static final Logger log = LoggerFactory.getLogger(VoucherClaimService.class);
    public static final String CLAIM_EVENT = "coupon.claim";
    public static final String ASYNC_CLAIM_EVENT = "coupon.claim.async";
    private static final long FAIL_IDEM_TTL_SECONDS = 300L;
    private static final long MISS_CACHE_TTL_SECONDS = 5L;
    private static final long REBUILD_LOCK_LEASE_MS = 3_000L;
    private static final int REBUILD_MAX_ATTEMPTS = 4;
    private static final long INVENTORY_SCAN_REFRESH_MS = 30_000L;

    private final OfferPlanMapper templateMapper;
    private final IssuedVoucherMapper userMapper;
    private final ClaimTicketMapper requestMapper;
    private final OfferInventoryMapper allocationMapper;
    private final OfferUserQuotaMapper userQuotaMapper;
    private final OfferStockGateway stockGateway;
    private final OutboxStore outboxStore;
    private final ObjectProvider<OutboxPublisher> outboxPublisherProvider;
    private final ObjectProvider<List<VoucherLifecycleHook>> lifecycleHooksProvider;
    private final ObjectMapper objectMapper;
    private final MarketingProperties properties;
    private final TransactionTemplate transactionTemplate;

    /** 本机近期发生过投放预扣的 inventoryId -> planId 集合，辅助 Sweeper 零遗漏巡检 K6 pending ZSet。 */
    private final ConcurrentHashMap<Long, Long> trackedInventories = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> cachedOpenInventories = new ConcurrentHashMap<>();
    private volatile long lastInventoryRefreshMs;

    public VoucherClaimService(OfferPlanMapper templateMapper,
                               IssuedVoucherMapper userMapper,
                               ClaimTicketMapper requestMapper,
                               OfferInventoryMapper allocationMapper,
                               OfferStockGateway stockGateway,
                               OutboxStore outboxStore,
                               MarketingProperties properties,
                               PlatformTransactionManager transactionManager) {
        this(templateMapper, userMapper, requestMapper, allocationMapper, null, stockGateway, outboxStore,
                null, null, null, properties, transactionManager);
    }

    @Autowired
    public VoucherClaimService(OfferPlanMapper templateMapper,
                               IssuedVoucherMapper userMapper,
                               ClaimTicketMapper requestMapper,
                               OfferInventoryMapper allocationMapper,
                               OfferUserQuotaMapper userQuotaMapper,
                               OfferStockGateway stockGateway,
                               OutboxStore outboxStore,
                               ObjectProvider<OutboxPublisher> outboxPublisherProvider,
                               ObjectProvider<List<VoucherLifecycleHook>> lifecycleHooksProvider,
                               ObjectProvider<ObjectMapper> objectMapperProvider,
                               MarketingProperties properties,
                               PlatformTransactionManager transactionManager) {
        this.templateMapper = templateMapper;
        this.userMapper = userMapper;
        this.requestMapper = requestMapper;
        this.allocationMapper = allocationMapper;
        this.userQuotaMapper = userQuotaMapper;
        this.stockGateway = stockGateway;
        this.outboxStore = outboxStore;
        this.outboxPublisherProvider = outboxPublisherProvider;
        this.lifecycleHooksProvider = lifecycleHooksProvider;
        ObjectMapper resolvedMapper = objectMapperProvider == null ? null : objectMapperProvider.getIfAvailable();
        this.objectMapper = resolvedMapper == null ? new ObjectMapper().findAndRegisterModules() : resolvedMapper;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 活动投放预扣前置元数据快照：由上游 CampaignPageCache 透传，热路径 0 次 MySQL 查询直达 Redis Lua。
     */
    public record AllocationClaimMeta(
            long merchantId,
            OfferPlanStatus planStatus,
            int planMaxClaimsPerUser,
            LocalDateTime usableFrom,
            LocalDateTime usableUntil,
            InventoryStatus inventoryStatus,
            int inventoryMaxClaimsPerUser
    ) {
    }

    public IssuedVoucher claim(long userId, long templateId, IssuerScope source, String requestId) {
        return claimDirectInternal(userId, templateId, source, requestId);
    }

    /**
     * C 端直领入口：禁止通过枚举 planId 直接领取平台定向发券模板。
     */
    public IssuedVoucher claimDirect(long userId, long templateId, String requestId) {
        OfferPlan template = loadOpenTemplate(templateId);
        if (template.getIssuerScope() == IssuerScope.PLATFORM) {
            throw new BizException(ErrorCode.FORBIDDEN, "定向发放优惠券不支持自行领取");
        }
        return claimDirectInternal(userId, templateId, IssuerScope.MERCHANT, requestId);
    }

    public IssuedVoucher claimAllocation(long userId, long templateId, long inventoryId, IssuerScope source, String requestId) {
        return claimAllocation(userId, templateId, inventoryId, source, requestId, null, null);
    }

    /**
     * 活动同步领券：与异步领券统一走同槽预扣前置 Lua（写入 K4/K5/K6），抢中后直接内联落库提交。
     */
    public IssuedVoucher claimAllocation(long userId,
                                         long templateId,
                                         long inventoryId,
                                         IssuerScope source,
                                         String requestId,
                                         ClaimAttribution attribution,
                                         AllocationClaimMeta meta) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("领券不能在外层事务中调用");
        }
        if (inventoryId <= 0) {
            throw new BizException(ErrorCode.VALIDATION, "投放标识不能为空");
        }
        String trimmedRequestId = validateRequestId(requestId);
        IssuerScope safeSource = source == null ? IssuerScope.MERCHANT : source;
        String hash = requestHash(userId, templateId, inventoryId, safeSource);
        String attrHash = attributionHash(attribution);

        MetaOrReplay resolvedMeta = resolveAllocationMetaOrReplay(
                userId, templateId, inventoryId, trimmedRequestId, hash, attribution, meta);
        if (resolvedMeta.replayVoucher() != null) {
            return resolvedMeta.replayVoucher();
        }
        AllocationClaimMeta activeMeta = resolvedMeta.meta();
        long ttl = reservationTtl(activeMeta.usableUntil());
        long ticketId = IdWorker.getId();
        HoldReservation reservation;
        try {
            reservation = reserveAllocationWithRebuild(
                    inventoryId, templateId, userId, activeMeta, ttl, trimmedRequestId, hash, attrHash, safeSource, ticketId);
        } catch (RuntimeException exception) {
            // 预扣前置阶段尚未触达 DB 短事务，任何异常（含 Redis 连接/超时）均确定未落库，立即通知释放新客 newlock。
            notifyClaimTerminalFailed(userId, activeMeta.merchantId(), templateId, inventoryId, trimmedRequestId, attribution);
            throw exception;
        }

        if (reservation.isConflict()) {
            throw conflictException(attribution);
        }
        if (reservation.isReplay()) {
            return handleSyncReplay(userId, templateId, inventoryId, trimmedRequestId, hash, attribution, reservation);
        }
        if (!reservation.isReserved()) {
            throw holdError(reservation);
        }

        String token = UUID.randomUUID().toString().replace("-", "");
        PersistOutcome outcome = persistReservedTicket(
                ticketId, userId, templateId, inventoryId, trimmedRequestId, hash, attrHash, safeSource,
                reservation.planSeq(), reservation.invSeq(), token, ttl, attribution, activeMeta.merchantId(), false);
        if (outcome.replayedVoucher() != null) {
            return outcome.replayedVoucher();
        }
        if (outcome.inProgressConflict()) {
            throw new BizException(ErrorCode.CONFLICT, "同一请求正在处理，请稍后用原请求号重试");
        }

        OfferPlan template = loadTemplateForCommit(templateId);
        try {
            return commitAndRelease(outcome.ticket(), template, safeSource, token, attribution);
        } catch (BizException exception) {
            if (terminalFailure(exception)) {
                failOwned(outcome.ticket().getId(), token, exception.getMessage(), attribution);
            }
            throw exception;
        }
    }

    /**
     * 异步秒杀领券：向后兼容 5 参签名。
     */
    public ClaimReceipt claimAllocationAsync(long userId, long templateId, long inventoryId, IssuerScope source, String requestId) {
        return claimAllocationAsync(userId, templateId, inventoryId, source, requestId, null, null);
    }

    /**
     * 异步秒杀领券（预扣前置版）：
     * 1. 无任何 DB 事务和 DB 写入的前提下直接执行同槽 Lua 预扣（99% 售罄/超限领严格 0 次 MySQL 查询与写入）；
     * 2. 仅抢中名额的 1% 请求开启极短本地事务一次性写入 claim_ticket(RESERVED) + Outbox 事件；
     * 3. 事务提交后推进 K5(H->R)、移出 K6 并事件驱动唤醒 OutboxPublisher。
     */
    public ClaimReceipt claimAllocationAsync(long userId,
                                             long templateId,
                                             long inventoryId,
                                             IssuerScope source,
                                             String requestId,
                                             ClaimAttribution attribution,
                                             AllocationClaimMeta meta) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("领券不能在外层事务中调用");
        }
        if (inventoryId <= 0) {
            throw new BizException(ErrorCode.VALIDATION, "投放标识不能为空");
        }
        String trimmedRequestId = validateRequestId(requestId);
        IssuerScope safeSource = source == null ? IssuerScope.MERCHANT : source;
        String hash = requestHash(userId, templateId, inventoryId, safeSource);
        String attrHash = attributionHash(attribution);

        MetaOrReplay resolved = resolveAllocationMetaOrReplay(
                userId, templateId, inventoryId, trimmedRequestId, hash, attribution, meta);
        if (resolved.replayReceipt() != null) {
            return resolved.replayReceipt();
        }
        AllocationClaimMeta activeMeta = resolved.meta();
        long ttl = reservationTtl(activeMeta.usableUntil());
        long ticketId = IdWorker.getId();
        HoldReservation reservation;
        try {
            reservation = reserveAllocationWithRebuild(
                    inventoryId, templateId, userId, activeMeta, ttl, trimmedRequestId, hash, attrHash, safeSource, ticketId);
        } catch (RuntimeException exception) {
            // 预扣前置阶段尚未触达 DB 短事务，任何异常（含 Redis 连接/超时）均确定未落库，立即通知释放新客 newlock。
            notifyClaimTerminalFailed(userId, activeMeta.merchantId(), templateId, inventoryId, trimmedRequestId, attribution);
            throw exception;
        }

        if (reservation.isConflict()) {
            throw conflictException(attribution);
        }
        if (reservation.isReplay()) {
            return handleAsyncReplay(trimmedRequestId, reservation);
        }
        if (!reservation.isReserved()) {
            throw holdError(reservation);
        }

        String token = UUID.randomUUID().toString().replace("-", "");
        PersistOutcome outcome = persistReservedTicket(
                ticketId, userId, templateId, inventoryId, trimmedRequestId, hash, attrHash, safeSource,
                reservation.planSeq(), reservation.invSeq(), token, ttl, attribution, activeMeta.merchantId(), true);
        if (outcome.replayedReceipt() != null) {
            return outcome.replayedReceipt();
        }
        triggerOutboxWakeup();
        return new ClaimReceipt(trimmedRequestId, "RESERVED", null, null, null);
    }

    /**
     * 仅查 Redis K5 的 0-DB 幂等前置探测（供上游 CampaignClaimService 在新客/会员资格校验不通过时做同 requestId 断网重试短路）。
     * 参数或渠道哈希冲突直接抛 CONFLICT；命中 H/R/S 返回回执；F 或未命中返回 Optional.empty()。
     */
    public Optional<ClaimReceipt> findCachedIdempotentReceipt(long userId,
                                                              long templateId,
                                                              long inventoryId,
                                                              String requestId,
                                                              IssuerScope source,
                                                              ClaimAttribution attribution) {
        if (inventoryId <= 0 || requestId == null || requestId.isBlank()) {
            return Optional.empty();
        }
        String trimmed = validateRequestId(requestId);
        CachedClaimState cached = safeReadIdemState(templateId, inventoryId, userId, trimmed);
        if (cached == null) {
            return Optional.empty();
        }
        IssuerScope safeSource = source == null ? IssuerScope.MERCHANT : source;
        String expectedReqHash = requestHash(userId, templateId, inventoryId, safeSource);
        String expectedAttrHash = attributionHash(attribution);
        if (!Objects.equals(expectedReqHash, cached.requestHash())
                || !Objects.equals(expectedAttrHash, cached.attrHash() == null ? "" : cached.attrHash())) {
            throw conflictException(attribution);
        }
        if (cached.isHoldingOrReserved()) {
            return Optional.of(new ClaimReceipt(trimmed, "RESERVED", null, null, null));
        }
        if (cached.isSucceeded() && cached.voucherId() != null) {
            IssuedVoucher coupon = resolveCouponFromCacheOrDb(cached.voucherId(), cached.couponJson());
            return Optional.of(new ClaimReceipt(trimmed, "SUCCESS", cached.voucherId(), coupon, null));
        }
        return Optional.empty();
    }

    public void completeAsyncClaim(long requestRowId, String token) {
        completeAsyncClaim(requestRowId, token, null);
    }

    /**
     * 消费异步领券事件，完成数据库落库、更新 K5 终态与 3A 归因联动。
     * 严禁在外层事务中调用：必须保证 commit() 独立事务提交后再释放 Redis 预扣标记与回调生命周期钩子。
     */
    public void completeAsyncClaim(long requestRowId, String token, ClaimAttribution payloadAttribution) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("异步领券落库不能在外层事务中调用");
        }
        ClaimTicket current = requestMapper.selectById(requestRowId);
        if (current == null || current.getStatus() == ClaimTicketStatus.FAILED) {
            return;
        }
        if (current.getInventoryId() == null || current.getInventoryId() <= 0) {
            return;
        }
        ClaimAttribution effectiveAttribution = mergeAttribution(current, payloadAttribution);
        if (current.getStatus() == ClaimTicketStatus.SUCCEEDED) {
            // 极端 kill -9 兜底：若 commit() 已提交但在 finishAllocationHold/归因前进程崩溃，重投消息时幂等补齐 K5 与归因。
            if (current.getVoucherId() != null) {
                IssuedVoucher coupon = userMapper.selectById(current.getVoucherId());
                OfferPlan template = templateMapper.selectById(current.getPlanId());
                if (coupon != null && template != null) {
                    finalizeAfterCommit(current, template, coupon, effectiveAttribution);
                }
            }
            return;
        }
        if (token == null || !token.equals(current.getReservationToken())) {
            // 已接管的票据由新持有者继续处理，旧消息无需再次竞争租约。
            return;
        }
        try {
            OfferPlan template = loadOpenTemplate(current.getPlanId());
            IssuerScope source = current.getIssuerScope() == null ? IssuerScope.MERCHANT : current.getIssuerScope();
            commitAndRelease(current, template, source, token, effectiveAttribution);
        } catch (BizException exception) {
            if (!terminalFailure(exception)) {
                throw exception;
            }
            failOwned(requestRowId, token, exception.getMessage(), effectiveAttribution);
        }
    }

    /**
     * 查单接口：活动投放路径优先读 Redis K5（0 DB）→ 独立 5s miss 负缓存 → 回源 DB 并单调条件回填 K5。
     */
    public ClaimReceipt findClaimTicket(long userId, long templateId, long inventoryId, String requestId) {
        String trimmed = validateRequestId(requestId);
        if (inventoryId > 0) {
            CachedClaimState cached = safeReadIdemState(templateId, inventoryId, userId, trimmed);
            if (cached != null) {
                return receiptFromCachedState(trimmed, cached);
            }
            if (safeIsClaimMissCached(templateId, inventoryId, userId, trimmed)) {
                throw new BizException(ErrorCode.NOT_FOUND, "领取请求不存在");
            }
        }
        ClaimTicket row = find(userId, templateId, inventoryId, trimmed);
        if (row == null) {
            if (inventoryId > 0) {
                safeMarkClaimMissCached(templateId, inventoryId, userId, trimmed, MISS_CACHE_TTL_SECONDS);
            }
            throw new BizException(ErrorCode.NOT_FOUND, "领取请求不存在");
        }
        String status = switch (row.getStatus()) {
            case SUCCEEDED -> "SUCCESS";
            case FAILED -> "FAILED";
            case RESERVED -> "RESERVED";
            case PENDING -> "PENDING";
        };
        IssuedVoucher coupon = row.getStatus() == ClaimTicketStatus.SUCCEEDED && row.getVoucherId() != null
                ? userMapper.selectById(row.getVoucherId())
                : null;
        String failureReason = row.getStatus() == ClaimTicketStatus.FAILED ? row.getFailureReason() : null;
        if (inventoryId > 0) {
            backfillIdemFromRow(row, coupon);
        }
        return new ClaimReceipt(trimmed, status, row.getVoucherId(), coupon, failureReason);
    }

    public ClaimTicket findRequestByUserCouponId(long voucherId) {
        return requestMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getVoucherId, voucherId));
    }

    public record ClaimReceipt(String requestId, String status, Long voucherId, IssuedVoucher coupon, String failureReason) {
    }

    /**
     * Sweeper：巡检各活跃投放的 Redis K6（pending ZSet）超时成员，核对 MySQL claim_ticket：
     * - DB 已有 RESERVED/SUCCEEDED：推进 K5 并移出 K6，绝不回补；
     * - DB 已有 FAILED：释放预扣并清零 redis_applied；
     * - DB 无行（扣完 Redis 后、写库前 JVM 崩溃）：先写完备非空列 Fencing Tombstone 封死晚到线程，再原子回补并清零 redis_applied。
     */
    public int sweepPendingHolds() {
        return sweepPendingHolds(false);
    }

    public int sweepPendingHolds(boolean forceRefreshInventories) {
        Map<Long, Long> targets = collectSweepInventories(forceRefreshInventories);
        if (targets.isEmpty()) {
            return 0;
        }
        int swept = 0;
        for (Map.Entry<Long, Long> entry : targets.entrySet()) {
            long inventoryId = entry.getKey();
            long planId = entry.getValue();
            List<PendingHoldMember> expired;
            try {
                expired = stockGateway.scanExpiredPendingHolds(planId, inventoryId, 200);
            } catch (RuntimeException exception) {
                log.warn("Sweeper 扫描投放 K6 失败。planId={}, inventoryId={}", planId, inventoryId, exception);
                continue;
            }
            if (expired == null || expired.isEmpty()) {
                continue;
            }
            for (PendingHoldMember member : expired) {
                if (processExpiredPendingHold(planId, inventoryId, member)) {
                    swept++;
                }
            }
            if (!cachedOpenInventories.containsKey(inventoryId)) {
                try {
                    if (stockGateway.countPendingHolds(planId, inventoryId) == 0L) {
                        trackedInventories.remove(inventoryId, planId);
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
        return swept;
    }

    private boolean processExpiredPendingHold(long planId, long inventoryId, PendingHoldMember member) {
        long userId = member.userId();
        long tid = member.ticketId();
        String requestId = member.requestId();
        ClaimTicket row = find(userId, planId, inventoryId, requestId);
        if (row != null) {
            return reconcilePendingWithExistingRow(planId, inventoryId, member, row);
        }
        CachedClaimState cached = safeReadIdemState(planId, inventoryId, userId, requestId);
        String scopeCode = (cached != null && cached.issuerScope() != null && !cached.issuerScope().isBlank())
                ? cached.issuerScope()
                : IssuerScope.MERCHANT.getCode();
        String reqHash = (cached != null && cached.requestHash() != null && cached.requestHash().length() == 64)
                ? cached.requestHash()
                : requestHash(userId, planId, inventoryId, IssuerScope.fromCode(scopeCode));
        String reason = "预扣超时未落库自动回收";
        LocalDateTime now = LocalDateTime.now();
        int inserted = requestMapper.insertTombstoneIgnore(
                tid, userId, planId, inventoryId, requestId, reqHash, scopeCode, reason, now);
        if (inserted == 0) {
            // 晚到的原事务刚完成落库，回查 DB 行按既有行分支处理，严禁误回补。
            ClaimTicket raced = find(userId, planId, inventoryId, requestId);
            if (raced != null) {
                return reconcilePendingWithExistingRow(planId, inventoryId, member, raced);
            }
            return false;
        }
        try {
            stockGateway.releaseAllocationHold(inventoryId, planId, userId, requestId, tid, reason, FAIL_IDEM_TTL_SECONDS, true);
            requestMapper.clearRedisApplied(tid, LocalDateTime.now());
        } catch (RuntimeException exception) {
            // 写完 Tombstone 后若 Redis 瞬时异常，保留 redis_applied=1 交由 recoverStuck 兜底重试清零。
            log.warn("Sweeper 写 Tombstone 后释放 Redis 预扣失败，等待 recoverStuck 兜底。tid={}", tid, exception);
            return false;
        }
        OfferPlan plan = templateMapper.selectById(planId);
        long merchantId = plan == null || plan.getMerchantId() == null ? 0L : plan.getMerchantId();
        notifyClaimTerminalFailed(userId, merchantId, planId, inventoryId, requestId, null);
        return true;
    }

    private boolean reconcilePendingWithExistingRow(long planId, long inventoryId, PendingHoldMember member, ClaimTicket row) {
        long tid = member.ticketId();
        if (row.getStatus() == ClaimTicketStatus.SUCCEEDED) {
            if (row.getId().equals(tid) && row.getVoucherId() != null) {
                IssuedVoucher coupon = userMapper.selectById(row.getVoucherId());
                OfferPlan template = templateMapper.selectById(planId);
                if (coupon != null && template != null) {
                    finalizeAfterCommit(row, template, coupon, mergeAttribution(row, null));
                }
            }
            stockGateway.removePendingHold(planId, inventoryId, member);
            return false;
        }
        if (row.getStatus() == ClaimTicketStatus.RESERVED || row.getStatus() == ClaimTicketStatus.PENDING) {
            if (row.getId().equals(tid)) {
                safeCommitAllocationHold(planId, inventoryId, member.userId(), member.requestId(), tid, 300L);
            } else {
                // 该 pending 成员是已落库票据之外的孤儿多余预扣，仅按自身 tid 令牌安全回补。
                stockGateway.releaseAllocationHold(inventoryId, planId, member.userId(), member.requestId(), tid,
                        "多余预扣自动回收", FAIL_IDEM_TTL_SECONDS, false);
                return true;
            }
            return false;
        }
        // row.status == FAILED
        stockGateway.releaseAllocationHold(inventoryId, planId, member.userId(), member.requestId(), tid,
                row.getFailureReason() == null ? "领取失败" : row.getFailureReason(), FAIL_IDEM_TTL_SECONDS, row.getId().equals(tid));
        if (row.getId().equals(tid) && Integer.valueOf(1).equals(row.getRedisApplied())) {
            requestMapper.clearRedisApplied(row.getId(), LocalDateTime.now());
        }
        return true;
    }

    private Map<Long, Long> collectSweepInventories(boolean forceRefresh) {
        long nowMs = System.currentTimeMillis();
        if (forceRefresh || lastInventoryRefreshMs == 0L || nowMs - lastInventoryRefreshMs >= INVENTORY_SCAN_REFRESH_MS) {
            lastInventoryRefreshMs = nowMs;
            LocalDateTime recentSince = LocalDateTime.now().minusHours(2);
            List<OfferInventory> rows = allocationMapper.selectList(Wrappers.<OfferInventory>lambdaQuery()
                    .select(OfferInventory::getId, OfferInventory::getPlanId)
                    .eq(OfferInventory::getStatus, InventoryStatus.OPEN)
                    .or()
                    .ge(OfferInventory::getUpdateTime, recentSince));
            cachedOpenInventories.clear();
            for (OfferInventory row : rows) {
                if (row.getId() != null && row.getPlanId() != null) {
                    cachedOpenInventories.put(row.getId(), row.getPlanId());
                }
            }
        }
        Map<Long, Long> merged = new LinkedHashMap<>(cachedOpenInventories);
        merged.putAll(trackedInventories);
        return merged;
    }

    public int recoverStuck(Duration olderThan) {
        List<ClaimTicket> pendingRefunds = requestMapper.selectList(Wrappers.<ClaimTicket>lambdaQuery()
                .select(ClaimTicket::getId)
                .eq(ClaimTicket::getStatus, ClaimTicketStatus.FAILED)
                .eq(ClaimTicket::getRedisApplied, 1)
                .orderByAsc(ClaimTicket::getId).last("LIMIT 200"));
        for (ClaimTicket row : pendingRefunds) {
            clearFailedReservation(row.getId());
        }
        LocalDateTime deadline = LocalDateTime.now().minus(olderThan);
        // 限制单轮扫描恢复条数，避免积压过长时一次性拉取全部超时票据撑爆内存或长期占用调度线程。
        List<ClaimTicket> stuck = requestMapper.selectList(Wrappers.<ClaimTicket>lambdaQuery()
                .in(ClaimTicket::getStatus, ClaimTicketStatus.PENDING, ClaimTicketStatus.RESERVED)
                .isNotNull(ClaimTicket::getReservationToken)
                .le(ClaimTicket::getLeaseUntil, deadline)
                .orderByAsc(ClaimTicket::getId)
                .last("LIMIT 200"));
        int recovered = 0;
        for (ClaimTicket request : stuck) {
            String token = UUID.randomUUID().toString().replace("-", "");
            if (!lease(request.getId(), token)) {
                continue;
            }
            try {
                OfferPlan template = loadOpenTemplate(request.getPlanId());
                finishOwned(template, request.getId(),
                        request.getIssuerScope() == null ? IssuerScope.MERCHANT : request.getIssuerScope(), token);
                recovered++;
            } catch (BizException exception) {
                if (terminalFailure(exception)) {
                    failOwned(request.getId(), token, exception.getMessage(), mergeAttribution(request, null));
                }
            }
        }
        return recovered;
    }

    public long receivedCount(long userId, long inventoryId) {
        return userMapper.selectCount(Wrappers.<IssuedVoucher>lambdaQuery()
                .eq(IssuedVoucher::getUserId, userId)
                .eq(IssuedVoucher::getInventoryId, inventoryId));
    }

    public boolean hasMerchantVoucher(long userId, long merchantId) {
        return userMapper.countByUserAndMerchant(userId, merchantId) > 0;
    }

    public boolean hasRedeemedMerchantVoucher(long userId, long merchantId) {
        return userMapper.countRedeemedByUserAndMerchant(userId, merchantId) > 0;
    }

    /**
     * 方案直领与批量发券入口（inventoryId == 0，走物理隔离的 planInventory 键，保持兼容）。
     */
    private IssuedVoucher claimDirectInternal(long userId, long templateId, IssuerScope source, String requestId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("领券不能在外层事务中调用");
        }
        String trimmedRequestId = validateRequestId(requestId);
        String hash = requestHash(userId, templateId, 0L, source);
        ClaimTicket existing = find(userId, templateId, 0L, trimmedRequestId);
        if (existing != null && !hash.equals(existing.getRequestHash())) {
            throw new BizException(ErrorCode.CONFLICT, "同一幂等键的参数不一致");
        }
        if (existing != null && existing.getStatus() == ClaimTicketStatus.SUCCEEDED) {
            return userMapper.selectById(existing.getVoucherId());
        }
        OfferPlan template = loadOpenTemplate(templateId);
        ClaimTicket request = begin(userId, templateId, 0L, trimmedRequestId, hash, source);
        if (request.getStatus() == ClaimTicketStatus.SUCCEEDED) {
            return userMapper.selectById(request.getVoucherId());
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        if (!lease(request.getId(), token)) {
            ClaimTicket latest = requestMapper.selectById(request.getId());
            if (latest != null && latest.getStatus() == ClaimTicketStatus.SUCCEEDED) {
                return userMapper.selectById(latest.getVoucherId());
            }
            throw new BizException(ErrorCode.CONFLICT, "同一请求正在处理，请稍后用原请求号重试");
        }
        return finishOwned(template, request.getId(), source, token);
    }

    private IssuedVoucher finishOwned(OfferPlan template, long requestRowId, IssuerScope source, String token) {
        ClaimTicket ticket = reserveOwned(requestRowId, template, token, false);
        try {
            return commitAndRelease(ticket, template, source, token, mergeAttribution(ticket, null));
        } catch (BizException exception) {
            if (terminalFailure(exception)) {
                failOwned(requestRowId, token, exception.getMessage(), mergeAttribution(ticket, null));
            }
            throw exception;
        }
    }

    private static boolean terminalFailure(BizException exception) {
        return exception.getErrorCode() == ErrorCode.VALIDATION || exception.getErrorCode() == ErrorCode.NOT_FOUND;
    }

    private ClaimTicket reserveOwned(long id, OfferPlan template, String token, boolean async) {
        try {
            return transactionTemplate.execute(status -> {
                ClaimTicket ticket = requestMapper.lockById(id);
                requireOwner(ticket, token);
                if (ticket.getStatus() == ClaimTicketStatus.PENDING) {
                    StockDecision decision;
                    if (ticket.getInventoryId() != null && ticket.getInventoryId() > 0) {
                        OfferInventory allocation = allocationMapper.selectById(ticket.getInventoryId());
                        if (allocation == null || allocation.getStatus() != InventoryStatus.OPEN) {
                            throw new BizException(ErrorCode.VALIDATION, "投放不可用");
                        }
                        decision = reserveAllocationStockLegacy(template, allocation, ticket, ticket.getUserId());
                    } else {
                        decision = reservePlanStock(template, ticket);
                    }
                    if (!decision.ok()) {
                        throw stockError(decision);
                    }
                    Integer allocationCount = ticket.getInventoryId() != null && ticket.getInventoryId() > 0
                            ? decision.allocCount() : null;
                    if (requestMapper.markReserved(id, token, decision.claimSeq(), allocationCount, LocalDateTime.now()) != 1) {
                        throw lostLease();
                    }
                }
                if (async) {
                    outboxStore.append("claim-async:" + id + ":" + token, ASYNC_CLAIM_EVENT, String.valueOf(id),
                            buildAsyncPayload(id, token, ticket.getUserId(), mergeAttribution(ticket, null)));
                }
                return ticket;
            });
        } catch (BizException exception) {
            if (terminalFailure(exception)) {
                failOwned(id, token, exception.getMessage(), null);
            }
            throw exception;
        }
    }

    /**
     * 预扣前置：解析活动投放元数据；仅当模板/投放非 OPEN（无秒杀洪峰）时执行 1 次 DB 幂等兜底，
     * 保障停发/过期后已成功请求的重放仍返回原券（兼容 RepairChecksTest）。
     */
    private MetaOrReplay resolveAllocationMetaOrReplay(long userId,
                                                       long templateId,
                                                       long inventoryId,
                                                       String trimmedRequestId,
                                                       String reqHash,
                                                       ClaimAttribution attribution,
                                                       AllocationClaimMeta providedMeta) {
        AllocationClaimMeta meta = providedMeta;
        if (meta == null) {
            OfferPlan plan = templateMapper.selectById(templateId);
            if (plan == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "优惠券模板不存在");
            }
            OfferInventory inv = allocationMapper.selectById(inventoryId);
            if (inv == null) {
                throw new BizException(ErrorCode.VALIDATION, "投放不可用");
            }
            meta = new AllocationClaimMeta(
                    plan.getMerchantId() == null ? 0L : plan.getMerchantId(),
                    plan.getStatus(),
                    OfferPolicyRules.maxClaimsPerUser(plan.getClaimPolicy()),
                    plan.getUsableFrom(),
                    plan.getUsableUntil(),
                    inv.getStatus(),
                    inv.getMaxClaimsPerUser() == null ? 1 : inv.getMaxClaimsPerUser());
        }
        LocalDateTime now = LocalDateTime.now();
        boolean planOpen = meta.planStatus() == OfferPlanStatus.OPEN;
        boolean inWindow = (meta.usableFrom() == null || !now.isBefore(meta.usableFrom()))
                && (meta.usableUntil() == null || !now.isAfter(meta.usableUntil()));
        boolean invOpen = meta.inventoryStatus() == InventoryStatus.OPEN;
        if (planOpen && inWindow && invOpen) {
            return new MetaOrReplay(meta, null, null);
        }
        // 非 OPEN 态已无秒杀洪峰：查 1 次 DB 兜底历史 SUCCEEDED 幂等重放与参数篡改校验。
        ClaimTicket existing = find(userId, templateId, inventoryId, trimmedRequestId);
        if (existing != null) {
            validateExistingTicketConsistency(existing, reqHash, attribution);
            if (existing.getStatus() == ClaimTicketStatus.SUCCEEDED && existing.getVoucherId() != null) {
                IssuedVoucher voucher = userMapper.selectById(existing.getVoucherId());
                ClaimReceipt receipt = new ClaimReceipt(trimmedRequestId, "SUCCESS", existing.getVoucherId(), voucher, null);
                return new MetaOrReplay(meta, voucher, receipt);
            }
        }
        if (!planOpen) {
            throw new BizException(ErrorCode.VALIDATION, "优惠券已结束");
        }
        if (!inWindow) {
            throw new BizException(ErrorCode.VALIDATION, "不在优惠券领取时间");
        }
        throw new BizException(ErrorCode.VALIDATION, "投放不可用");
    }

    /**
     * 同槽预扣前置 Lua + 单飞回源（先读 K7 epoch 与 ZCARD K6，再在显式事务 lockById 内统计 DB 余量，免疫 RC 读撕裂）。
     */
    private HoldReservation reserveAllocationWithRebuild(long inventoryId,
                                                         long templateId,
                                                         long userId,
                                                         AllocationClaimMeta meta,
                                                         long ttlSeconds,
                                                         String trimmedRequestId,
                                                         String reqHash,
                                                         String attrHash,
                                                         IssuerScope source,
                                                         long ticketId) {
        trackedInventories.putIfAbsent(inventoryId, templateId);
        long leaseMs = Math.max(5_000L, properties.getOffer().getPendingHoldLease().toMillis());
        HoldReservation first = stockGateway.reserveAllocationHold(
                inventoryId, templateId, userId, meta.inventoryMaxClaimsPerUser(), meta.planMaxClaimsPerUser(),
                -1, ttlSeconds, trimmedRequestId, reqHash, attrHash, source.getCode(), ticketId, leaseMs, "0");
        if (!first.isNeedsStock()) {
            return first;
        }
        for (int attempt = 0; attempt < REBUILD_MAX_ATTEMPTS; attempt++) {
            String lockOwner = UUID.randomUUID().toString().replace("-", "");
            if (stockGateway.tryAcquireRebuildLock(templateId, inventoryId, lockOwner, REBUILD_LOCK_LEASE_MS)) {
                try {
                    String epoch = stockGateway.readAllocationEpoch(templateId, inventoryId);
                    // A 先于 B：先读 Redis K6（尚未落库在途预扣），再在显式事务 lockById 内读 DB 一致性快照。
                    long pendingHolds = stockGateway.countPendingHolds(templateId, inventoryId);
                    RebuildSnapshot snapshot = transactionTemplate.execute(status -> {
                        OfferInventory locked = allocationMapper.lockById(inventoryId);
                        if (locked == null || locked.getStatus() != InventoryStatus.OPEN) {
                            throw new BizException(ErrorCode.VALIDATION, "投放不可用");
                        }
                        int dbReserved = countInFlightReserved(inventoryId);
                        int remaining = (int) Math.max(0L,
                                (long) locked.getQuantity() - locked.getClaimedCount() - dbReserved - pendingHolds);
                        int limit = locked.getMaxClaimsPerUser() == null
                                ? meta.inventoryMaxClaimsPerUser()
                                : locked.getMaxClaimsPerUser();
                        return new RebuildSnapshot(remaining, limit);
                    });
                    HoldReservation retried = stockGateway.reserveAllocationHold(
                            inventoryId, templateId, userId, snapshot.invLimit(), meta.planMaxClaimsPerUser(),
                            snapshot.remaining(), ttlSeconds, trimmedRequestId, reqHash, attrHash,
                            source.getCode(), ticketId, leaseMs, epoch);
                    if (!retried.isNeedsStock()) {
                        return retried;
                    }
                } finally {
                    safeReleaseRebuildLock(templateId, inventoryId, lockOwner);
                }
            } else {
                sleepQuietly(25L);
                HoldReservation retried = stockGateway.reserveAllocationHold(
                        inventoryId, templateId, userId, meta.inventoryMaxClaimsPerUser(), meta.planMaxClaimsPerUser(),
                        -1, ttlSeconds, trimmedRequestId, reqHash, attrHash, source.getCode(), ticketId, leaseMs, "0");
                if (!retried.isNeedsStock()) {
                    return retried;
                }
            }
        }
        throw new BizException(ErrorCode.CONFLICT, "当前抢券人数较多，请稍后重试");
    }

    /**
     * 抢中名额后的极短本地事务：
     * - 仅执行 INSERT IGNORE claim_ticket(RESERVED) +（返回 1 时）Outbox 追加；
     * - 冲突（返回 0）绝不写 Outbox，退出事务后按已有行状态精确分流（支持 FAILED 同参重开，多余 tid 精准回补）；
     * - 事务抛异常区分明确回滚（立即回补）与提交结果未知（只读核验；连查库失败则交 Sweeper 裁决防超卖）。
     */
    private PersistOutcome persistReservedTicket(long ticketId,
                                                 long userId,
                                                 long templateId,
                                                 long inventoryId,
                                                 String trimmedRequestId,
                                                 String reqHash,
                                                 String attrHash,
                                                 IssuerScope source,
                                                 int planSeq,
                                                 int invSeq,
                                                 String token,
                                                 long ttlSeconds,
                                                 ClaimAttribution attribution,
                                                 long merchantId,
                                                 boolean async) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime leaseUntil = now.plus(properties.getOffer().getClaimRecoverAfter());
        Long activityId = attribution == null ? null : attribution.activityId();
        Long channelId = attribution == null ? null : attribution.channelId();
        Long visitId = attribution == null ? null : attribution.visitId();
        String asyncPayload = async ? buildAsyncPayload(ticketId, token, userId, attribution) : null;

        Boolean inserted;
        try {
            inserted = transactionTemplate.execute(status -> {
                int rows = requestMapper.insertReservedIgnore(
                        ticketId, userId, templateId, inventoryId, activityId, channelId, visitId,
                        trimmedRequestId, reqHash, source.getCode(), planSeq, invSeq, token, leaseUntil, now);
                if (rows == 1 && async) {
                    outboxStore.append("claim-async:" + ticketId + ":" + token, ASYNC_CLAIM_EVENT,
                            String.valueOf(ticketId), asyncPayload);
                }
                return rows == 1;
            });
        } catch (RuntimeException exception) {
            return handlePersistException(exception, ticketId, userId, templateId, inventoryId,
                    trimmedRequestId, reqHash, source, planSeq, invSeq, token, ttlSeconds, attribution, merchantId, async);
        }

        if (Boolean.TRUE.equals(inserted)) {
            safeCommitAllocationHold(templateId, inventoryId, userId, trimmedRequestId, ticketId, ttlSeconds);
            ClaimTicket created = buildTransientReservedTicket(
                    ticketId, userId, templateId, inventoryId, activityId, channelId, visitId,
                    trimmedRequestId, reqHash, source, planSeq, invSeq, token, leaseUntil);
            return new PersistOutcome(created, null, null, false);
        }

        return handleDuplicateAfterInsertIgnore(
                ticketId, userId, templateId, inventoryId, trimmedRequestId, reqHash, source,
                planSeq, invSeq, token, ttlSeconds, attribution, merchantId, async);
    }

    private PersistOutcome handlePersistException(RuntimeException exception,
                                                  long ticketId,
                                                  long userId,
                                                  long templateId,
                                                  long inventoryId,
                                                  String trimmedRequestId,
                                                  String reqHash,
                                                  IssuerScope source,
                                                  int planSeq,
                                                  int invSeq,
                                                  String token,
                                                  long ttlSeconds,
                                                  ClaimAttribution attribution,
                                                  long merchantId,
                                                  boolean async) {
        if (isDefiniteRollbackException(exception)) {
            safeReleaseOrphanHold(inventoryId, templateId, userId, trimmedRequestId, ticketId, false);
            notifyClaimTerminalFailed(userId, merchantId, templateId, inventoryId, trimmedRequestId, attribution);
            throw exception;
        }
        // 结果未知异常（如 COMMIT 应答超时）：先尝试只读核验 DB 是否已实际提交。
        ClaimTicket verified;
        try {
            verified = find(userId, templateId, inventoryId, trimmedRequestId);
        } catch (RuntimeException verifyFailure) {
            // MySQL 不可达无法判定提交结果：严禁盲目回补（防超卖），保留 K4/K5(H)/K6 交由 Sweeper 裁决。
            log.warn("短事务异常且只读核验失败，保留预扣交由 Sweeper 裁决。tid={}", ticketId, verifyFailure);
            throw exception;
        }
        if (verified != null && Objects.equals(verified.getId(), ticketId)) {
            if (verified.getStatus() == ClaimTicketStatus.FAILED) {
                throw new BizException(ErrorCode.CONFLICT, "领取超时未完成，请重试");
            }
            if (verified.getStatus() == ClaimTicketStatus.SUCCEEDED && verified.getVoucherId() != null) {
                IssuedVoucher coupon = userMapper.selectById(verified.getVoucherId());
                return new PersistOutcome(verified, coupon,
                        new ClaimReceipt(trimmedRequestId, "SUCCESS", verified.getVoucherId(), coupon, null), false);
            }
            safeCommitAllocationHold(templateId, inventoryId, userId, trimmedRequestId, ticketId, ttlSeconds);
            return new PersistOutcome(verified, null, null, false);
        }
        // 核验确认本 tid 未落盘：安全回补本次预扣。
        safeReleaseOrphanHold(inventoryId, templateId, userId, trimmedRequestId, ticketId, false);
        notifyClaimTerminalFailed(userId, merchantId, templateId, inventoryId, trimmedRequestId, attribution);
        throw exception;
    }

    private PersistOutcome handleDuplicateAfterInsertIgnore(long ticketId,
                                                            long userId,
                                                            long templateId,
                                                            long inventoryId,
                                                            String trimmedRequestId,
                                                            String reqHash,
                                                            IssuerScope source,
                                                            int planSeq,
                                                            int invSeq,
                                                            String token,
                                                            long ttlSeconds,
                                                            ClaimAttribution attribution,
                                                            long merchantId,
                                                            boolean async) {
        ClaimTicket existing = find(userId, templateId, inventoryId, trimmedRequestId);
        if (existing == null) {
            safeReleaseOrphanHold(inventoryId, templateId, userId, trimmedRequestId, ticketId, false);
            notifyClaimTerminalFailed(userId, merchantId, templateId, inventoryId, trimmedRequestId, attribution);
            throw new BizException(ErrorCode.CONFLICT, "领取请求冲突，请重试");
        }
        if (Objects.equals(existing.getId(), ticketId)) {
            if (existing.getStatus() == ClaimTicketStatus.FAILED) {
                throw new BizException(ErrorCode.CONFLICT, "领取超时未完成，请重试");
            }
            if (existing.getStatus() == ClaimTicketStatus.SUCCEEDED && existing.getVoucherId() != null) {
                IssuedVoucher voucher = userMapper.selectById(existing.getVoucherId());
                return new PersistOutcome(existing, voucher,
                        new ClaimReceipt(trimmedRequestId, "SUCCESS", existing.getVoucherId(), voucher, null), false);
            }
            safeCommitAllocationHold(templateId, inventoryId, userId, trimmedRequestId, ticketId, ttlSeconds);
            return new PersistOutcome(existing, null, null, false);
        }

        // existing.id != ticketId：校验参数与渠道是否被篡改；若篡改先精准退回本次多余 tid 预扣再抛 CONFLICT。
        try {
            validateExistingTicketConsistency(existing, reqHash, attribution);
        } catch (BizException conflict) {
            safeReleaseOrphanHold(inventoryId, templateId, userId, trimmedRequestId, ticketId, false);
            throw conflict;
        }

        if (existing.getStatus() == ClaimTicketStatus.FAILED) {
            // 支持同 requestId 终态失败重开：先确保旧失败行已清理旧 hold，再删旧行并插入新 tid 行，保持 K4 == ticket.id 不变量。
            if (Integer.valueOf(1).equals(existing.getRedisApplied())) {
                clearFailedReservation(existing.getId());
            }
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime leaseUntil = now.plus(properties.getOffer().getClaimRecoverAfter());
            Long activityId = attribution == null ? null : attribution.activityId();
            Long channelId = attribution == null ? null : attribution.channelId();
            Long visitId = attribution == null ? null : attribution.visitId();
            String asyncPayload = async ? buildAsyncPayload(ticketId, token, userId, attribution) : null;
            Boolean reopened = transactionTemplate.execute(status -> {
                ClaimTicket locked = requestMapper.lockById(existing.getId());
                if (locked == null || locked.getStatus() != ClaimTicketStatus.FAILED
                        || Integer.valueOf(1).equals(locked.getRedisApplied())) {
                    return false;
                }
                if (requestMapper.deleteFailedUnapplied(locked.getId()) != 1) {
                    return false;
                }
                int rows = requestMapper.insertReservedIgnore(
                        ticketId, userId, templateId, inventoryId, activityId, channelId, visitId,
                        trimmedRequestId, reqHash, source.getCode(), planSeq, invSeq, token, leaseUntil, now);
                if (rows == 1 && async) {
                    outboxStore.append("claim-async:" + ticketId + ":" + token, ASYNC_CLAIM_EVENT,
                            String.valueOf(ticketId), asyncPayload);
                }
                return rows == 1;
            });
            if (Boolean.TRUE.equals(reopened)) {
                safeCommitAllocationHold(templateId, inventoryId, userId, trimmedRequestId, ticketId, ttlSeconds);
                ClaimTicket created = buildTransientReservedTicket(
                        ticketId, userId, templateId, inventoryId, activityId, channelId, visitId,
                        trimmedRequestId, reqHash, source, planSeq, invSeq, token, leaseUntil);
                return new PersistOutcome(created, null, null, false);
            }
            safeReleaseOrphanHold(inventoryId, templateId, userId, trimmedRequestId, ticketId, false);
            throw new BizException(ErrorCode.CONFLICT, "同一请求正在处理，请稍后用原请求号重试");
        }

        // DB 已有其他 tid 的有效票据（如 K5 过期后的重放）：立即退回本次多余 tid 预扣，不碰既有票据的预扣。
        safeReleaseOrphanHold(inventoryId, templateId, userId, trimmedRequestId, ticketId, false);
        if (existing.getStatus() == ClaimTicketStatus.SUCCEEDED && existing.getVoucherId() != null) {
            IssuedVoucher voucher = userMapper.selectById(existing.getVoucherId());
            return new PersistOutcome(existing, voucher,
                    new ClaimReceipt(trimmedRequestId, "SUCCESS", existing.getVoucherId(), voucher, null), false);
        }
        return new PersistOutcome(existing, null,
                new ClaimReceipt(trimmedRequestId, "RESERVED", null, null, null), true);
    }

    private ClaimReceipt handleAsyncReplay(String trimmedRequestId, HoldReservation reservation) {
        if (CachedClaimState.STATE_SUCCEEDED.equals(reservation.state()) && reservation.voucherId() != null) {
            IssuedVoucher coupon = resolveCouponFromCacheOrDb(reservation.voucherId(), reservation.couponJson());
            return new ClaimReceipt(trimmedRequestId, "SUCCESS", reservation.voucherId(), coupon, null);
        }
        return new ClaimReceipt(trimmedRequestId, "RESERVED", null, null, null);
    }

    private IssuedVoucher handleSyncReplay(long userId,
                                           long templateId,
                                           long inventoryId,
                                           String trimmedRequestId,
                                           String reqHash,
                                           ClaimAttribution attribution,
                                           HoldReservation reservation) {
        if (CachedClaimState.STATE_SUCCEEDED.equals(reservation.state()) && reservation.voucherId() != null) {
            IssuedVoucher coupon = resolveCouponFromCacheOrDb(reservation.voucherId(), reservation.couponJson());
            if (coupon != null) {
                return coupon;
            }
        }
        ClaimTicket existing = find(userId, templateId, inventoryId, trimmedRequestId);
        if (existing != null) {
            validateExistingTicketConsistency(existing, reqHash, attribution);
            if (existing.getStatus() == ClaimTicketStatus.SUCCEEDED && existing.getVoucherId() != null) {
                return userMapper.selectById(existing.getVoucherId());
            }
        }
        throw new BizException(ErrorCode.CONFLICT, "同一请求正在处理，请稍后用原请求号重试");
    }

    private IssuedVoucher commitAndRelease(ClaimTicket ticket,
                                           OfferPlan template,
                                           IssuerScope source,
                                           String token,
                                           ClaimAttribution attribution) {
        IssuedVoucher coupon = commit(ticket.getId(), ticket.getUserId(), template, source, token);
        finalizeAfterCommit(ticket, template, coupon, attribution);
        return coupon;
    }

    private void finalizeAfterCommit(ClaimTicket ticket,
                                     OfferPlan template,
                                     IssuedVoucher coupon,
                                     ClaimAttribution attribution) {
        long ticketId = ticket.getId();
        boolean isAllocation = ticket.getInventoryId() != null && ticket.getInventoryId() > 0;
        releaseCommittedHold(ticketId, () -> {
            if (isAllocation) {
                String couponJson = serializeCouponQuietly(coupon);
                String attrHash = attributionHash(attribution);
                String scopeCode = ticket.getIssuerScope() == null
                        ? IssuerScope.MERCHANT.getCode() : ticket.getIssuerScope().getCode();
                int planSeq = coupon.getClaimSeq() != null ? coupon.getClaimSeq()
                        : (ticket.getClaimSeq() == null ? 0 : ticket.getClaimSeq());
                int invSeq = ticket.getAllocReceiveCount() == null ? 0 : ticket.getAllocReceiveCount();
                long ttl = Math.max(600L, reservationTtl(template.getUsableUntil()));
                stockGateway.finishAllocationHold(
                        template.getId(), ticket.getInventoryId(), ticket.getUserId(), ticket.getRequestId(),
                        ticketId, coupon.getId(), couponJson, ticket.getRequestHash(), attrHash, scopeCode,
                        planSeq, invSeq, ttl);
            } else {
                stockGateway.releaseHold(template.getId(), ticketId);
            }
        });
        dispatchVoucherIssuedHooks(ticket, template, coupon, attribution);
    }

    /**
     * 3A 级联事件瘦身：
     * - 存在 VoucherLifecycleHook 实现时直接回调完成归因与资格缓存失效（消灭 coupon.claim 级联 Outbox）；
     * - 若尚无钩子实现或钩子执行异常，自动幂等补发 coupon.claim 降级兜底，确保归因与监控零遗漏。
     */
    private void dispatchVoucherIssuedHooks(ClaimTicket ticket,
                                            OfferPlan template,
                                            IssuedVoucher coupon,
                                            ClaimAttribution attribution) {
        List<VoucherLifecycleHook> hooks = lifecycleHooksProvider == null ? null : lifecycleHooksProvider.getIfAvailable();
        if (hooks == null || hooks.isEmpty()) {
            appendFallbackClaimEvent(ticket.getId(), coupon.getId(), template.getId());
            return;
        }
        long merchantId = template.getMerchantId() == null ? 0L : template.getMerchantId();
        long inventoryId = ticket.getInventoryId() == null ? 0L : ticket.getInventoryId();
        boolean hookFailed = false;
        for (VoucherLifecycleHook hook : hooks) {
            try {
                hook.onVoucherIssued(ticket.getUserId(), merchantId, template.getId(), inventoryId,
                        coupon.getId(), ticket.getRequestId(), attribution);
            } catch (RuntimeException exception) {
                hookFailed = true;
                log.warn("执行券发放后置钩子失败，将降级补发 coupon.claim 事件。ticketId={}, voucherId={}",
                        ticket.getId(), coupon.getId(), exception);
            }
        }
        if (hookFailed) {
            appendFallbackClaimEvent(ticket.getId(), coupon.getId(), template.getId());
        }
    }

    private void appendFallbackClaimEvent(long ticketId, long voucherId, long templateId) {
        try {
            outboxStore.append("claim:" + ticketId, CLAIM_EVENT, String.valueOf(voucherId),
                    "{\"voucherId\":" + voucherId + ",\"templateId\":" + templateId + "}");
        } catch (DataIntegrityViolationException ignored) {
            // 降级补发幂等：同一 ticket 仅生成一条 coupon.claim 事件。
        } catch (RuntimeException exception) {
            log.warn("降级补发 coupon.claim 事件失败。ticketId={}, voucherId={}", ticketId, voucherId, exception);
        }
    }

    private void releaseCommittedHold(long ticketId, Runnable release) {
        try {
            release.run();
        } catch (RuntimeException exception) {
            // 数据库已确认发券。残留标记带有 TTL，清理失败不能触发库存补偿。
            log.warn("领券已成功，预扣标记等待过期。ticketId={}", ticketId, exception);
        }
    }

    private long reservationTtl(LocalDateTime usableUntil) {
        if (usableUntil == null) {
            return 300L;
        }
        return Math.max(60L, Duration.between(LocalDateTime.now(), usableUntil).getSeconds());
    }

    private StockDecision reservePlanStock(OfferPlan template, ClaimTicket ticket) {
        // 方案库存变更也持有此行锁。仅在缓存缺失时用已提交的余量扣除在途票据重建。
        OfferPlan current = templateMapper.lockOwned(template.getId(), template.getMerchantId());
        if (current == null || current.getStatus() != OfferPlanStatus.OPEN) {
            throw new BizException(ErrorCode.VALIDATION, "优惠券已结束");
        }
        int limit = OfferPolicyRules.maxClaimsPerUser(current.getClaimPolicy());
        long ttl = reservationTtl(current.getUsableUntil());
        StockDecision decision = stockGateway.tryAcquire(current.getId(), ticket.getUserId(), limit, -1, ttl, ticket.getId());
        if (!StockDecision.NEEDS_STOCK.equals(decision.reason())) {
            return decision;
        }
        long reserved = requestMapper.selectCount(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getPlanId, current.getId())
                .eq(ClaimTicket::getInventoryId, 0L)
                .eq(ClaimTicket::getStatus, ClaimTicketStatus.RESERVED));
        int available = (int) Math.max(0L, current.getInventoryQty() - reserved);
        return stockGateway.tryAcquire(current.getId(), ticket.getUserId(), limit, available, ttl, ticket.getId());
    }

    private StockDecision reserveAllocationStockLegacy(OfferPlan template, OfferInventory allocation, ClaimTicket current, long userId) {
        long inventoryId = allocation.getId();
        int templateLimit = OfferPolicyRules.maxClaimsPerUser(template.getClaimPolicy());
        long ttl = reservationTtl(template.getUsableUntil());
        StockDecision decision = stockGateway.tryAcquireAllocation(inventoryId, template.getId(), userId,
                allocation.getMaxClaimsPerUser(), templateLimit, -1, ttl, current.getId());
        if (!StockDecision.NEEDS_STOCK.equals(decision.reason())) {
            return decision;
        }
        long pendingHolds = stockGateway.countPendingHolds(template.getId(), inventoryId);
        OfferInventory locked = allocationMapper.lockById(inventoryId);
        if (locked == null || locked.getStatus() != InventoryStatus.OPEN) {
            throw new BizException(ErrorCode.VALIDATION, "投放不可用");
        }
        int inFlightCount = countInFlightReserved(inventoryId);
        int remaining = (int) Math.max(0L, (long) locked.getQuantity() - locked.getClaimedCount() - inFlightCount - pendingHolds);
        return stockGateway.tryAcquireAllocation(inventoryId, template.getId(), userId,
                locked.getMaxClaimsPerUser(), templateLimit, remaining, ttl, current.getId());
    }

    private static String validateRequestId(String requestId) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 64) {
            throw new BizException(ErrorCode.VALIDATION, "requestId 长度必须在 1 到 64 之间");
        }
        return requestId.trim();
    }

    private static String requestHash(long userId, long templateId, long inventoryId, IssuerScope source) {
        String scope = source == null ? "" : source.getCode();
        return RequestHashes.sha256(inventoryId == 0
                ? userId + "|" + templateId + "|" + scope
                : userId + "|" + templateId + "|" + inventoryId + "|" + scope);
    }

    static String attributionHash(ClaimAttribution attribution) {
        if (attribution == null || (attribution.activityId() == null && attribution.channelId() == null)) {
            return "";
        }
        return RequestHashes.sha256(
                (attribution.activityId() == null ? "" : attribution.activityId().toString())
                        + "|"
                        + (attribution.channelId() == null ? "" : attribution.channelId().toString()));
    }

    private void failOwned(long id, String token, String reason, ClaimAttribution attribution) {
        String safeReason = reason == null || reason.isBlank() ? "领取失败" : reason.trim();
        if (safeReason.length() > 256) {
            safeReason = safeReason.substring(0, 256);
        }
        // 先持久化失败与原因，再退还预扣。进程中断后，同一请求重试或定时任务会继续清理残留标记。
        if (requestMapper.markFailed(id, token, safeReason, LocalDateTime.now()) == 1) {
            ClaimTicket cleared = clearFailedReservation(id);
            if (cleared != null) {
                OfferPlan plan = templateMapper.selectById(cleared.getPlanId());
                long merchantId = plan == null || plan.getMerchantId() == null ? 0L : plan.getMerchantId();
                long invId = cleared.getInventoryId() == null ? 0L : cleared.getInventoryId();
                notifyClaimTerminalFailed(cleared.getUserId(), merchantId, cleared.getPlanId(), invId,
                        cleared.getRequestId(), mergeAttribution(cleared, attribution));
            }
        }
    }

    private ClaimTicket clearFailedReservation(long id) {
        return transactionTemplate.execute(status -> {
            ClaimTicket row = requestMapper.lockById(id);
            if (row != null && row.getStatus() == ClaimTicketStatus.FAILED && Integer.valueOf(1).equals(row.getRedisApplied())) {
                releaseFailedReservation(row);
                requestMapper.update(null, Wrappers.<ClaimTicket>lambdaUpdate()
                        .eq(ClaimTicket::getId, id).set(ClaimTicket::getRedisApplied, 0));
            }
            return row;
        });
    }

    private void releaseFailedReservation(ClaimTicket row) {
        long plan = row.getPlanId();
        long id = row.getId();
        if (row.getInventoryId() != null && row.getInventoryId() > 0) {
            long inventory = row.getInventoryId();
            stockGateway.releaseAllocationHold(
                    inventory, plan, row.getUserId(), row.getRequestId(), id,
                    row.getFailureReason() == null ? "领取失败" : row.getFailureReason(),
                    FAIL_IDEM_TTL_SECONDS, true);
        } else {
            Integer hold = stockGateway.readHold(plan, id);
            if (hold != null) {
                stockGateway.compensate(plan, row.getUserId(), hold, id);
            }
        }
    }

    private void requireOwner(ClaimTicket row, String token) {
        if (row == null || !token.equals(row.getReservationToken())
                || (row.getStatus() != ClaimTicketStatus.PENDING && row.getStatus() != ClaimTicketStatus.RESERVED)) {
            throw lostLease();
        }
    }

    private BizException lostLease() {
        return new BizException(ErrorCode.CONFLICT, "领取票据已由其他执行者处理");
    }

    private boolean lease(long id, String token) {
        LocalDateTime now = LocalDateTime.now();
        return requestMapper.acquireLease(id, token, now.plus(properties.getOffer().getClaimRecoverAfter()), now) == 1;
    }

    /**
     * 异步/同步落库发券核心事务（去活动级全局 FOR UPDATE 热点锁）：
     * 1. 主事务外以 auto-commit 幂等创建 (user_id, plan_id) 锚点行，严禁嵌套 REQUIRES_NEW；
     * 2. 主事务严格 DAG 锁序：offer_user_quota 点锁 → claim_ticket 行锁 → 校验单场/总限领 → 插券与更新票据 → 事务末尾 claimOne 立即 COMMIT。
     */
    private IssuedVoucher commit(long requestId, long userId, OfferPlan template, IssuerScope source, String token) {
        if (userQuotaMapper != null) {
            userQuotaMapper.insertIgnoreAnchor(userId, template.getId(), LocalDateTime.now());
        }
        return transactionTemplate.execute(status -> {
            OfferUserQuota quotaAnchor = userQuotaMapper == null
                    ? null : userQuotaMapper.lockByUserAndPlan(userId, template.getId());
            ClaimTicket current = requestMapper.lockById(requestId);
            if (current != null && current.getStatus() == ClaimTicketStatus.SUCCEEDED) {
                return userMapper.selectById(current.getVoucherId());
            }
            requireOwner(current, token);
            long inventoryId = current.getInventoryId() == null ? 0L : current.getInventoryId();
            int limit = OfferPolicyRules.maxClaimsPerUser(template.getClaimPolicy());
            if (inventoryId > 0) {
                // 不再对活动级 offer_inventory 加 FOR UPDATE 热点锁；外层 offer_user_quota(user_id, plan_id) 点锁
                // 已严格串行化同一用户对该投放的并发落库，保证单场已领计数零幻读。
                OfferInventory allocation = allocationMapper.selectById(inventoryId);
                Long allocOwned = userMapper.selectCount(Wrappers.<IssuedVoucher>lambdaQuery()
                        .eq(IssuedVoucher::getUserId, userId)
                        .eq(IssuedVoucher::getInventoryId, inventoryId));
                if (allocation == null || (allocOwned != null && allocOwned >= allocation.getMaxClaimsPerUser())) {
                    throw new BizException(ErrorCode.VALIDATION, "已达到本场领取上限");
                }
            }
            LocalDateTime now = LocalDateTime.now();
            // 已持有 offer_user_quota(user_id, plan_id) 主键点锁时，使用无 FOR UPDATE 覆盖索引读消除 InnoDB 1213 Gap Lock 死锁。
            Integer latestSeq = userQuotaMapper != null
                    ? userMapper.selectMaxClaimSeq(userId, template.getId())
                    : userMapper.lockLatestClaimSeq(userId, template.getId());
            int anchorSeq = quotaAnchor == null || quotaAnchor.getClaimSeq() == null ? 0 : quotaAnchor.getClaimSeq();
            int currentMaxSeq = Math.max(anchorSeq, latestSeq == null ? 0 : latestSeq);
            if (currentMaxSeq >= limit) {
                throw new BizException(ErrorCode.VALIDATION, "已达到领取上限");
            }
            int dbClaimSeq = currentMaxSeq + 1;
            IssuedVoucher coupon = new IssuedVoucher();
            coupon.setUserId(userId);
            coupon.setPlanId(template.getId());
            coupon.setInventoryId(inventoryId);
            coupon.setClaimSeq(dbClaimSeq);
            coupon.setIssuerScope(source);
            coupon.setGrantedAt(now);
            coupon.setUsableFrom(now);
            coupon.setUsableUntil(validEnd(template, now));
            coupon.setStatus(VoucherStatus.AVAILABLE);
            try {
                userMapper.insert(coupon);
            } catch (DataIntegrityViolationException exception) {
                throw new BizException(ErrorCode.CONFLICT, "领取记录冲突，请使用原请求重试");
            }
            if (userQuotaMapper != null) {
                userQuotaMapper.updateClaimSeq(userId, template.getId(), dbClaimSeq, now);
            }
            if (requestMapper.succeed(requestId, token, coupon.getId(), dbClaimSeq, now) != 1) {
                throw lostLease();
            }
            // 将库存条件扣减置于事务最末尾，将 offer_inventory / offer_plan 行锁持有时间压缩至单条 UPDATE + COMMIT。
            if (inventoryId == 0) {
                if (templateMapper.decrementStock(template.getId(), 1, now) != 1) {
                    throw new BizException(ErrorCode.VALIDATION, "库存不足或优惠券已结束");
                }
            } else {
                if (allocationMapper.claimOne(inventoryId, now) != 1) {
                    throw new BizException(ErrorCode.VALIDATION, "投放库存不足");
                }
            }
            return coupon;
        });
    }

    private ClaimTicket begin(long userId, long templateId, long inventoryId, String requestId, String hash, IssuerScope source) {
        ClaimTicket existing = find(userId, templateId, inventoryId, requestId);
        if (existing == null) {
            ClaimTicket created = new ClaimTicket();
            created.setUserId(userId);
            created.setPlanId(templateId);
            created.setInventoryId(inventoryId);
            created.setRequestId(requestId);
            created.setRequestHash(hash);
            created.setIssuerScope(source);
            created.setStatus(ClaimTicketStatus.PENDING);
            created.setRedisApplied(0);
            try {
                requestMapper.insert(created);
                return created;
            } catch (DataIntegrityViolationException exception) {
                existing = find(userId, templateId, inventoryId, requestId);
            }
        }
        if (existing == null) {
            throw new BizException(ErrorCode.CONFLICT, "领取请求冲突");
        }
        if (!hash.equals(existing.getRequestHash())) {
            throw new BizException(ErrorCode.CONFLICT, "同一幂等键的参数不一致");
        }
        if (existing.getStatus() == ClaimTicketStatus.FAILED) {
            long id = existing.getId();
            transactionTemplate.executeWithoutResult(status -> {
                ClaimTicket row = requestMapper.lockById(id);
                if (row.getStatus() == ClaimTicketStatus.FAILED) {
                    releaseFailedReservation(row);
                    requestMapper.reopenFailed(id, LocalDateTime.now());
                }
            });
            return requestMapper.selectById(id);
        }
        return existing;
    }

    private OfferPlan loadOpenTemplate(long templateId) {
        OfferPlan template = templateMapper.selectById(templateId);
        LocalDateTime now = LocalDateTime.now();
        if (template == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "优惠券模板不存在");
        }
        if (template.getStatus() != OfferPlanStatus.OPEN) {
            throw new BizException(ErrorCode.VALIDATION, "优惠券已结束");
        }
        if (now.isBefore(template.getUsableFrom()) || now.isAfter(template.getUsableUntil())) {
            throw new BizException(ErrorCode.VALIDATION, "不在优惠券领取时间");
        }
        return template;
    }

    private OfferPlan loadTemplateForCommit(long templateId) {
        OfferPlan template = templateMapper.selectById(templateId);
        if (template == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "优惠券模板不存在");
        }
        return template;
    }

    private LocalDateTime validEnd(OfferPlan template, LocalDateTime now) {
        JsonNode rule = OfferPolicyRules.parse(template.getBenefitPolicy(), "核销规则");
        int hours = rule.path("validityPeriodHours").asInt(0);
        LocalDateTime end = hours > 0 ? now.plusHours(hours) : template.getUsableUntil();
        return end.isAfter(template.getUsableUntil()) ? template.getUsableUntil() : end;
    }

    private ClaimTicket find(long userId, long templateId, long inventoryId, String requestId) {
        return requestMapper.selectOne(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getUserId, userId)
                .eq(ClaimTicket::getPlanId, templateId)
                .eq(ClaimTicket::getInventoryId, inventoryId)
                .eq(ClaimTicket::getRequestId, requestId));
    }

    private int countInFlightReserved(long inventoryId) {
        Long reserved = requestMapper.selectCount(Wrappers.<ClaimTicket>lambdaQuery()
                .eq(ClaimTicket::getInventoryId, inventoryId)
                .eq(ClaimTicket::getStatus, ClaimTicketStatus.RESERVED));
        return reserved == null ? 0 : reserved.intValue();
    }

    private BizException stockError(StockDecision decision) {
        if (decision.quotaExceeded()) {
            return new BizException(ErrorCode.VALIDATION, "已达到领取上限");
        }
        return new BizException(ErrorCode.VALIDATION, "库存不足");
    }

    private BizException holdError(HoldReservation reservation) {
        if (reservation.isQuotaExceeded()) {
            return new BizException(ErrorCode.VALIDATION, "已达到领取上限");
        }
        return new BizException(ErrorCode.VALIDATION, "库存不足");
    }

    private static BizException conflictException(ClaimAttribution attribution) {
        if (attribution != null && attribution.activityId() != null) {
            return new BizException(ErrorCode.CONFLICT, "同一领取请求不能改到别的渠道");
        }
        return new BizException(ErrorCode.CONFLICT, "同一幂等键的参数不一致");
    }

    private static void validateExistingTicketConsistency(ClaimTicket existing, String reqHash, ClaimAttribution attribution) {
        if (!Objects.equals(reqHash, existing.getRequestHash())) {
            throw new BizException(ErrorCode.CONFLICT, "同一幂等键的参数不一致");
        }
        if (attribution != null && attribution.activityId() != null && existing.getActivityId() != null) {
            if (!Objects.equals(existing.getActivityId(), attribution.activityId())
                    || !Objects.equals(existing.getChannelId(), attribution.channelId())) {
                throw new BizException(ErrorCode.CONFLICT, "同一领取请求不能改到别的渠道");
            }
        }
    }

    private static boolean isDefiniteRollbackException(RuntimeException exception) {
        return exception instanceof BizException
                || exception instanceof CannotGetJdbcConnectionException
                || exception instanceof DeadlockLoserDataAccessException
                || exception instanceof CannotAcquireLockException
                || exception instanceof DataIntegrityViolationException;
    }

    private String buildAsyncPayload(long requestRowId, String token, long userId, ClaimAttribution attribution) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestRowId", requestRowId);
        body.put("token", token);
        body.put("userId", userId);
        if (attribution != null) {
            if (attribution.activityId() != null) body.put("activityId", attribution.activityId());
            if (attribution.channelId() != null) body.put("channelId", attribution.channelId());
            if (attribution.visitId() != null) body.put("visitId", attribution.visitId());
            if (attribution.visitorId() != null && !attribution.visitorId().isBlank()) {
                body.put("visitorId", attribution.visitorId());
            }
            if (attribution.visitedAt() != null) body.put("visitedAt", attribution.visitedAt().toString());
            if (attribution.visitExpireAt() != null) body.put("visitExpireAt", attribution.visitExpireAt().toString());
        }
        try {
            return objectMapper.writeValueAsString(body);
        } catch (Exception exception) {
            return "{\"requestRowId\":" + requestRowId + ",\"token\":\"" + token + "\",\"userId\":" + userId + "}";
        }
    }

    private static ClaimAttribution mergeAttribution(ClaimTicket ticket, ClaimAttribution payloadAttribution) {
        Long activityId = payloadAttribution != null && payloadAttribution.activityId() != null
                ? payloadAttribution.activityId() : ticket.getActivityId();
        Long channelId = payloadAttribution != null && payloadAttribution.channelId() != null
                ? payloadAttribution.channelId() : ticket.getChannelId();
        Long visitId = payloadAttribution != null && payloadAttribution.visitId() != null
                ? payloadAttribution.visitId() : ticket.getVisitId();
        String visitorId = payloadAttribution == null ? null : payloadAttribution.visitorId();
        LocalDateTime visitedAt = payloadAttribution == null ? null : payloadAttribution.visitedAt();
        LocalDateTime visitExpireAt = payloadAttribution == null ? null : payloadAttribution.visitExpireAt();
        if (activityId == null && channelId == null && visitId == null && visitorId == null) {
            return null;
        }
        return new ClaimAttribution(activityId, channelId, visitId, visitorId, visitedAt, visitExpireAt);
    }

    private ClaimReceipt receiptFromCachedState(String requestId, CachedClaimState cached) {
        if (cached.isSucceeded()) {
            IssuedVoucher coupon = cached.voucherId() == null
                    ? null : resolveCouponFromCacheOrDb(cached.voucherId(), cached.couponJson());
            return new ClaimReceipt(requestId, "SUCCESS", cached.voucherId(), coupon, null);
        }
        if (cached.isFailed()) {
            return new ClaimReceipt(requestId, "FAILED", null, null, cached.failureReason());
        }
        return new ClaimReceipt(requestId, "RESERVED", null, null, null);
    }

    private void backfillIdemFromRow(ClaimTicket row, IssuedVoucher coupon) {
        if (row.getInventoryId() != null && row.getInventoryId() > 0 && row.getActivityId() == null) {
            // 历史老行缺少 activity_id/channel_id 归因列，无法还原 attrHash，跳过回填避免后续带凭证同 requestId 重试误报 CONFLICT。
            return;
        }
        String targetState = switch (row.getStatus()) {
            case SUCCEEDED -> CachedClaimState.STATE_SUCCEEDED;
            case FAILED -> CachedClaimState.STATE_FAILED;
            case RESERVED -> CachedClaimState.STATE_RESERVED;
            case PENDING -> null;
        };
        if (targetState == null) {
            return;
        }
        String attrHash = attributionHash(mergeAttribution(row, null));
        String scopeCode = row.getIssuerScope() == null ? IssuerScope.MERCHANT.getCode() : row.getIssuerScope().getCode();
        int planSeq = row.getClaimSeq() == null ? 0 : row.getClaimSeq();
        int invSeq = row.getAllocReceiveCount() == null ? 0 : row.getAllocReceiveCount();
        long ttl = switch (row.getStatus()) {
            case SUCCEEDED -> 600L;
            case FAILED -> FAIL_IDEM_TTL_SECONDS;
            default -> 60L;
        };
        String couponJson = coupon == null ? "" : serializeCouponQuietly(coupon);
        try {
            stockGateway.backfillClaimStatus(
                    row.getPlanId(), row.getInventoryId(), row.getUserId(), row.getRequestId(),
                    row.getId(), targetState, row.getRequestHash(), attrHash, scopeCode,
                    planSeq, invSeq, row.getVoucherId(), couponJson, row.getFailureReason(), ttl);
        } catch (RuntimeException exception) {
            log.warn("查单回源条件回填 K5 失败。ticketId={}", row.getId(), exception);
        }
    }

    private IssuedVoucher resolveCouponFromCacheOrDb(long voucherId, String couponJson) {
        if (couponJson != null && !couponJson.isBlank()) {
            try {
                return objectMapper.readValue(couponJson, IssuedVoucher.class);
            } catch (Exception ignored) {
            }
        }
        return userMapper.selectById(voucherId);
    }

    private String serializeCouponQuietly(IssuedVoucher coupon) {
        if (coupon == null) {
            return "";
        }
        try {
            return objectMapper.writeValueAsString(coupon);
        } catch (Exception ignored) {
            return "";
        }
    }

    private CachedClaimState safeReadIdemState(long planId, long inventoryId, long userId, String requestId) {
        try {
            return stockGateway.readIdemState(planId, inventoryId, userId, requestId);
        } catch (RuntimeException exception) {
            log.warn("读取 K5 票据缓存失败，降级回源 DB。inventoryId={}, userId={}", inventoryId, userId, exception);
            return null;
        }
    }

    private boolean safeIsClaimMissCached(long planId, long inventoryId, long userId, String requestId) {
        try {
            return stockGateway.isClaimMissCached(planId, inventoryId, userId, requestId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void safeMarkClaimMissCached(long planId, long inventoryId, long userId, String requestId, long ttlSeconds) {
        try {
            stockGateway.markClaimMissCached(planId, inventoryId, userId, requestId, ttlSeconds);
        } catch (RuntimeException ignored) {
        }
    }

    private void safeCommitAllocationHold(long planId, long inventoryId, long userId, String requestId, long ticketId, long ttlSeconds) {
        try {
            stockGateway.commitAllocationHold(planId, inventoryId, userId, requestId, ticketId, ttlSeconds);
        } catch (RuntimeException exception) {
            // 落库已成功，K5/K6 延迟同步由后续消费或 Sweeper 自动补齐。
            log.warn("提交 K5(H->R) 失败，交由后续消费或 Sweeper 同步。ticketId={}", ticketId, exception);
        }
    }

    private void safeReleaseOrphanHold(long inventoryId, long planId, long userId, String requestId, long ticketId, boolean markFailed) {
        try {
            stockGateway.releaseAllocationHold(inventoryId, planId, userId, requestId, ticketId,
                    markFailed ? "领取失败" : "", FAIL_IDEM_TTL_SECONDS, markFailed);
        } catch (RuntimeException exception) {
            log.warn("异常回补预扣失败，交由 Sweeper 兜底。ticketId={}", ticketId, exception);
        }
    }

    private void safeReleaseRebuildLock(long planId, long inventoryId, String ownerToken) {
        try {
            stockGateway.releaseRebuildLock(planId, inventoryId, ownerToken);
        } catch (RuntimeException ignored) {
        }
    }

    private void triggerOutboxWakeup() {
        OutboxPublisher publisher = outboxPublisherProvider == null ? null : outboxPublisherProvider.getIfAvailable();
        if (publisher != null) {
            try {
                publisher.triggerAsync();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void notifyClaimTerminalFailed(long userId,
                                           long merchantId,
                                           long planId,
                                           long inventoryId,
                                           String requestId,
                                           ClaimAttribution attribution) {
        List<VoucherLifecycleHook> hooks = lifecycleHooksProvider == null ? null : lifecycleHooksProvider.getIfAvailable();
        if (hooks == null || hooks.isEmpty()) {
            return;
        }
        for (VoucherLifecycleHook hook : hooks) {
            try {
                hook.onClaimTerminalFailed(userId, merchantId, planId, inventoryId, requestId, attribution);
            } catch (RuntimeException exception) {
                log.warn("通知领券终态失败钩子异常。userId={}, requestId={}", userId, requestId, exception);
            }
        }
    }

    private static ClaimTicket buildTransientReservedTicket(long ticketId,
                                                            long userId,
                                                            long planId,
                                                            long inventoryId,
                                                            Long activityId,
                                                            Long channelId,
                                                            Long visitId,
                                                            String requestId,
                                                            String reqHash,
                                                            IssuerScope source,
                                                            int planSeq,
                                                            int invSeq,
                                                            String token,
                                                            LocalDateTime leaseUntil) {
        ClaimTicket ticket = new ClaimTicket();
        ticket.setId(ticketId);
        ticket.setUserId(userId);
        ticket.setPlanId(planId);
        ticket.setInventoryId(inventoryId);
        ticket.setActivityId(activityId);
        ticket.setChannelId(channelId);
        ticket.setVisitId(visitId);
        ticket.setRequestId(requestId);
        ticket.setRequestHash(reqHash);
        ticket.setIssuerScope(source);
        ticket.setStatus(ClaimTicketStatus.RESERVED);
        ticket.setClaimSeq(planSeq);
        ticket.setAllocReceiveCount(invSeq);
        ticket.setRedisApplied(1);
        ticket.setReservationToken(token);
        ticket.setLeaseUntil(leaseUntil);
        return ticket;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private record MetaOrReplay(AllocationClaimMeta meta, IssuedVoucher replayVoucher, ClaimReceipt replayReceipt) {
    }

    private record RebuildSnapshot(int remaining, int invLimit) {
    }

    private record PersistOutcome(ClaimTicket ticket,
                                  IssuedVoucher replayedVoucher,
                                  ClaimReceipt replayedReceipt,
                                  boolean inProgressConflict) {
    }
}
