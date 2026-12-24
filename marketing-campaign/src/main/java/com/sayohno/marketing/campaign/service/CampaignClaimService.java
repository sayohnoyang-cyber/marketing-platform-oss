package com.sayohno.marketing.campaign.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.campaign.ActivityPhase;
import com.sayohno.marketing.campaign.dao.entity.CampaignClaimIntent;
import com.sayohno.marketing.campaign.dao.entity.CampaignConversion;
import com.sayohno.marketing.campaign.dao.mapper.CampaignChannelMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignClaimIntentMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignConversionMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignOfferMapper;
import com.sayohno.marketing.campaign.web.dto.ClaimTicketView;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.coupon.ClaimAttribution;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.outbox.OutboxPublisher;
import com.sayohno.marketing.common.outbox.OutboxStore;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.ClaimTicket;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;

/**
 * 活动领券编排、查单与转化归因服务：
 * 1. 前置关卡全无库化：HMAC 纯 CPU 验签 -> 单次 1 RTT 限流 Lua -> 双层 PageSnapshot 校验 -> 资格缓存与 K5 0-DB 幂等短路 -> 新客 120s 占锁；
 * 2. 彻底消除热路径前置写 campaign_claim_intent，归因上下文随 ClaimAttribution 透传至 VoucherClaimService 与 VoucherLifecycleHook 3A 直写；
 * 3. 查单 claimStatus 复用 PageSnapshot 与 K5 0-DB 查单，彻底剥离同步写归因并透传 pollAfterMs 反压提示。
 */
@Service
public class CampaignClaimService {
    public static final String CONVERSION_EVENT = "campaign.conversion";

    private final CampaignService campaignService;
    private final CampaignEntryService entryService;
    private final CampaignChannelMapper channelMapper;
    private final CampaignOfferMapper couponMapper;
    private final CampaignClaimIntentMapper intentMapper;
    private final CampaignConversionMapper conversionMapper;
    private final VoucherClaimService claimService;
    private final CampaignRateLimitService rateLimits;
    private final OutboxStore outboxStore;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final CampaignEligibilityCache eligibilityCache;
    private final MarketingProperties properties;
    private final ObjectProvider<OutboxPublisher> outboxPublisherProvider;

    public CampaignClaimService(CampaignService campaignService,
                                CampaignEntryService entryService,
                                CampaignChannelMapper channelMapper,
                                CampaignOfferMapper couponMapper,
                                CampaignClaimIntentMapper intentMapper,
                                CampaignConversionMapper conversionMapper,
                                VoucherClaimService claimService,
                                CampaignRateLimitService rateLimits,
                                OutboxStore outboxStore,
                                PlatformTransactionManager transactionManager,
                                Clock clock) {
        this(campaignService, entryService, channelMapper, couponMapper, intentMapper, conversionMapper,
                claimService, rateLimits, outboxStore, transactionManager, clock, null, new MarketingProperties(), null);
    }

    @Autowired
    public CampaignClaimService(CampaignService campaignService,
                                CampaignEntryService entryService,
                                CampaignChannelMapper channelMapper,
                                CampaignOfferMapper couponMapper,
                                CampaignClaimIntentMapper intentMapper,
                                CampaignConversionMapper conversionMapper,
                                VoucherClaimService claimService,
                                CampaignRateLimitService rateLimits,
                                OutboxStore outboxStore,
                                PlatformTransactionManager transactionManager,
                                Clock clock,
                                CampaignEligibilityCache eligibilityCache,
                                MarketingProperties properties,
                                ObjectProvider<OutboxPublisher> outboxPublisherProvider) {
        this.campaignService = campaignService;
        this.entryService = entryService;
        this.channelMapper = channelMapper;
        this.couponMapper = couponMapper;
        this.intentMapper = intentMapper;
        this.conversionMapper = conversionMapper;
        this.claimService = claimService;
        this.rateLimits = rateLimits;
        this.outboxStore = outboxStore;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.eligibilityCache = eligibilityCache;
        this.properties = properties == null ? new MarketingProperties() : properties;
        this.outboxPublisherProvider = outboxPublisherProvider;
    }

    /**
     * 活动同步领券入口（不加外层事务，避免 Redis 预扣与数据库提交边界错位）。
     */
    public IssuedVoucher claim(long userId, long activityId, long templateId, String requestId, String credential) {
        PreparedClaim prepared = prepareClaim(userId, activityId, templateId, requestId, credential);
        if (prepared.replayedReceipt() != null) {
            VoucherClaimService.ClaimReceipt replay = prepared.replayedReceipt();
            if ("SUCCESS".equals(replay.status()) && replay.coupon() != null) {
                return replay.coupon();
            }
            if ("RESERVED".equals(replay.status()) || "PENDING".equals(replay.status())) {
                throw new BizException(ErrorCode.CONFLICT, "同一请求正在处理，请稍后用原请求号重试");
            }
        }
        try {
            IssuedVoucher voucher = claimService.claimAllocation(
                    userId, templateId, prepared.inventoryId(), IssuerScope.MERCHANT, requestId,
                    prepared.attribution(), prepared.meta());
            // 幂等重放路径直接返回历史券不经 commit/SPI，此处兜底 CAS 释放刚占用的 newlock（已由 SPI 释放时无副作用）
            releaseNewLockIfAcquired(prepared, userId);
            return voucher;
        } catch (BizException exception) {
            releaseNewLockIfAcquired(prepared, userId);
            throw exception;
        }
    }

    /**
     * 可靠异步领券入口：前置零查库校验通过后直达 VoucherClaimService 同槽预扣前置 Lua，立即返回受理凭证。
     */
    public ClaimTicketView claimAsync(long userId, long activityId, long templateId, String requestId, String credential) {
        PreparedClaim prepared = prepareClaim(userId, activityId, templateId, requestId, credential);
        if (prepared.replayedReceipt() != null) {
            return toView(prepared.replayedReceipt(), pollAfterMsForStatus(prepared.replayedReceipt().status()));
        }
        try {
            VoucherClaimService.ClaimReceipt receipt = claimService.claimAllocationAsync(
                    userId, templateId, prepared.inventoryId(), IssuerScope.MERCHANT, requestId,
                    prepared.attribution(), prepared.meta());
            // 幂等重放直接返回终态（SUCCESS/FAILED 等非排队态）不经过异步消费 SPI，立即释放刚占用的 newlock
            if (!"RESERVED".equals(receipt.status()) && !"PENDING".equals(receipt.status())) {
                releaseNewLockIfAcquired(prepared, userId);
            }
            return toView(receipt, pollAfterMsForStatus(receipt.status()));
        } catch (BizException exception) {
            releaseNewLockIfAcquired(prepared, userId);
            throw exception;
        }
    }

    /**
     * 查询异步领券处理结果：复用双层活动快照与 Redis K5 0-DB 查单，彻底剥离写库归因，且不受活动暂停/下线/结束拦截。
     */
    public ClaimTicketView claimStatus(long userId, long activityId, long templateId, String requestId) {
        CampaignPageCache.PageSnapshot snapshot = entryService.loadActivitySnapshot(activityId);
        if (snapshot.planId() == null || !snapshot.planId().equals(templateId)) {
            throw new BizException(ErrorCode.NOT_FOUND, "这张券不属于这场活动");
        }
        if (snapshot.inventoryId() == null) {
            throw new BizException(ErrorCode.VALIDATION, "这场活动还没有投放");
        }
        VoucherClaimService.ClaimReceipt ticket = claimService.findClaimTicket(userId, templateId, snapshot.inventoryId(), requestId);
        return toView(ticket, pollAfterMsForStatus(ticket.status()));
    }

    /**
     * 供 VoucherLifecycleHook.onVoucherIssued 3A 方案直写归因调用：在短事务内幂等写入/更新意向投影与 CLAIM 转化记录。
     */
    public void recordIssuedAttribution(long userId,
                                        long planId,
                                        long inventoryId,
                                        long voucherId,
                                        String requestId,
                                        ClaimAttribution attribution) {
        if (attribution == null || attribution.activityId() == null) {
            return;
        }
        long activityId = attribution.activityId();
        Long channelId = attribution.channelId();
        long visitId = attribution.visitId() == null ? 0L : attribution.visitId();
        transactionTemplate.executeWithoutResult(status -> {
            upsertClaimIntent(activityId, inventoryId, channelId, visitId, userId, planId, requestId, voucherId);
            recordConversion("claim:" + voucherId, "CLAIM", activityId, channelId, attribution.visitId(),
                    userId, voucherId, null, LocalDateTime.now(clock));
        });
    }

    /**
     * 异步消费降级补发的 coupon.claim 事件时，优先从 claim_ticket 归因列（或历史 intent）幂等补齐归因。
     */
    public void completeClaimAttribution(long voucherId) {
        ClaimTicket ticket = claimService.findRequestByUserCouponId(voucherId);
        if (ticket != null && ticket.getActivityId() != null) {
            ClaimAttribution attr = new ClaimAttribution(
                    ticket.getActivityId(), ticket.getChannelId(), ticket.getVisitId(), null, null, null);
            recordIssuedAttribution(ticket.getUserId(), ticket.getPlanId(),
                    ticket.getInventoryId() == null ? 0L : ticket.getInventoryId(),
                    voucherId, ticket.getRequestId(), attr);
            return;
        }
        CampaignClaimIntent intent = findClaimIntent(voucherId, ticket);
        if (intent == null) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            if (intent.getVoucherId() == null) {
                intent.setVoucherId(voucherId);
                intentMapper.updateById(intent);
            }
            recordConversion("claim:" + voucherId, "CLAIM", intent.getActivityId(),
                    intent.getChannelId(), intent.getVisitId(), intent.getUserId(), voucherId, null, LocalDateTime.now(clock));
        });
    }

    private CampaignClaimIntent findClaimIntent(long voucherId, ClaimTicket ticket) {
        ClaimTicket req = ticket != null ? ticket : claimService.findRequestByUserCouponId(voucherId);
        if (req == null || req.getInventoryId() == null || req.getInventoryId() <= 0) {
            return null;
        }
        return intentMapper.selectOne(Wrappers.<CampaignClaimIntent>lambdaQuery()
                .eq(CampaignClaimIntent::getUserId, req.getUserId())
                .eq(CampaignClaimIntent::getPlanId, req.getPlanId())
                .eq(CampaignClaimIntent::getInventoryId, req.getInventoryId())
                .eq(CampaignClaimIntent::getRequestId, req.getRequestId()));
    }

    public void recordFromCouponEvent(String eventType, long voucherId, Long settlementId) {
        Long activityId = null;
        Long channelId = null;
        Long visitId = null;
        Long userId = null;
        CampaignClaimIntent intent = intentMapper.selectOne(Wrappers.<CampaignClaimIntent>lambdaQuery()
                .eq(CampaignClaimIntent::getVoucherId, voucherId));
        if (intent != null) {
            activityId = intent.getActivityId();
            channelId = intent.getChannelId();
            visitId = intent.getVisitId();
            userId = intent.getUserId();
        } else {
            // 核销、退款事件可能先于领取归因到达：优先读 claim_ticket 归因三列，其次回落历史 intent 表。
            ClaimTicket ticket = claimService.findRequestByUserCouponId(voucherId);
            if (ticket != null && ticket.getActivityId() != null) {
                activityId = ticket.getActivityId();
                channelId = ticket.getChannelId();
                visitId = ticket.getVisitId();
                userId = ticket.getUserId();
            } else {
                CampaignClaimIntent fallback = findClaimIntent(voucherId, ticket);
                if (fallback != null) {
                    activityId = fallback.getActivityId();
                    channelId = fallback.getChannelId();
                    visitId = fallback.getVisitId();
                    userId = fallback.getUserId();
                }
            }
        }
        if (activityId == null || userId == null) {
            return;
        }
        String type = "coupon.redeem".equals(eventType) ? "REDEEM" : "REFUND";
        long finalActivityId = activityId;
        Long finalChannelId = channelId;
        Long finalVisitId = visitId;
        long finalUserId = userId;
        transactionTemplate.executeWithoutResult(status -> recordConversion(
                type.toLowerCase() + ":" + (settlementId == null ? voucherId : settlementId),
                type, finalActivityId, finalChannelId, finalVisitId,
                finalUserId, voucherId, settlementId, LocalDateTime.now(clock)));
    }

    private PreparedClaim prepareClaim(long userId, long activityId, long templateId, String requestId, String credential) {
        // 1. 纯 CPU HMAC 验签提取 visitId/channelId（0 DB；99% 登录态 0 Redis，仅 <1% 匿名凭证走 Redis NX 绑定）
        CampaignEntryService.VerifiedVisit visit = entryService.verifyCredential(activityId, credential, userId);
        // 2. 单次 1 RTT 原子限流（单用户 2 QPS -> 活动总额 -> 渠道额度）
        rateLimits.admit(activityId, visit.channelId(), userId);
        // 3. 双层活动快照校验活动期态、渠道状态、券归属与投放（L1 命中 0 DB + 0 Redis）
        CampaignPageCache.PageSnapshot snapshot = entryService.loadActivitySnapshot(activityId);
        ActivityPhase phase = ActivityPhase.of(snapshot.status(), snapshot.warmupStartTime(),
                snapshot.startTime(), snapshot.endTime(), LocalDateTime.now(clock));
        if (!phase.claimOpen()) {
            throw new BizException(ErrorCode.CONFLICT, "活动未开场、已下线、已结束或已暂停，不能领取");
        }
        if (visit.channelId() != null) {
            CampaignPageCache.ChannelSnapshot channel = snapshot.findChannelById(visit.channelId());
            if (channel == null || channel.status() != 1) {
                throw new BizException(ErrorCode.CONFLICT, "渠道已停用");
            }
        }
        if (snapshot.planId() == null || !snapshot.planId().equals(templateId)) {
            throw new BizException(ErrorCode.NOT_FOUND, "这张券不属于这场活动");
        }
        if (snapshot.inventoryId() == null) {
            throw new BizException(ErrorCode.VALIDATION, "这场活动还没有投放");
        }
        long inventoryId = snapshot.inventoryId();
        ClaimAttribution attribution = visit.toClaimAttribution();
        VoucherClaimService.AllocationClaimMeta meta = toAllocationMeta(snapshot);

        // 4. 人群资格校验：仅当校验未通过时回探 Redis K5（0 DB）识别同 requestId 断网重试，老客随机刷单立拒且 0 DB 穿透
        String eligibilityReason = entryService.eligibilityFailure(snapshot.activityType(), snapshot.merchantId(), userId);
        if (eligibilityReason != null) {
            Optional<VoucherClaimService.ClaimReceipt> cached = claimService.findCachedIdempotentReceipt(
                    userId, templateId, inventoryId, requestId, IssuerScope.MERCHANT, attribution);
            if (cached.isPresent()) {
                return new PreparedClaim(inventoryId, snapshot.merchantId(), attribution, meta, null, cached.get());
            }
            throw new BizException(ErrorCode.VALIDATION, eligibilityReason);
        }

        // 5. 新客领取活动：占 120s 新客在途锁防并发双抢（同 requestId 可重入，明确失败立即 CAS 释放，成功/终态失败由 SPI 释放）
        String newLockToken = null;
        if ("新客领取活动".equals(snapshot.activityType()) && eligibilityCache != null) {
            String token = CampaignEligibilityCache.lockToken(templateId, inventoryId, requestId);
            if (!eligibilityCache.tryAcquireNewCustomerLock(snapshot.merchantId(), userId, token)) {
                throw new BizException(ErrorCode.CONFLICT, "当前有正在处理中的新客领券请求，请稍后再试");
            }
            newLockToken = token;
        }
        return new PreparedClaim(inventoryId, snapshot.merchantId(), attribution, meta, newLockToken, null);
    }

    private void releaseNewLockIfAcquired(PreparedClaim prepared, long userId) {
        if (prepared.newCustomerLockToken() != null && eligibilityCache != null) {
            eligibilityCache.releaseNewCustomerLock(prepared.merchantId(), userId, prepared.newCustomerLockToken());
        }
    }

    private void upsertClaimIntent(long activityId,
                                   long inventoryId,
                                   Long channelId,
                                   long visitId,
                                   long userId,
                                   long planId,
                                   String requestId,
                                   long voucherId) {
        if (requestId == null || requestId.isBlank()) {
            return;
        }
        CampaignClaimIntent existing = intentMapper.selectOne(Wrappers.<CampaignClaimIntent>lambdaQuery()
                .eq(CampaignClaimIntent::getUserId, userId)
                .eq(CampaignClaimIntent::getPlanId, planId)
                .eq(CampaignClaimIntent::getInventoryId, inventoryId)
                .eq(CampaignClaimIntent::getRequestId, requestId));
        if (existing != null) {
            if (existing.getVoucherId() == null) {
                existing.setVoucherId(voucherId);
                intentMapper.updateById(existing);
            }
            return;
        }
        CampaignClaimIntent intent = new CampaignClaimIntent();
        intent.setActivityId(activityId);
        intent.setInventoryId(inventoryId);
        intent.setChannelId(channelId);
        intent.setVisitId(visitId);
        intent.setUserId(userId);
        intent.setPlanId(planId);
        intent.setRequestId(requestId);
        intent.setVoucherId(voucherId);
        try {
            intentMapper.insert(intent);
        } catch (DataIntegrityViolationException ignored) {
            CampaignClaimIntent raced = intentMapper.selectOne(Wrappers.<CampaignClaimIntent>lambdaQuery()
                    .eq(CampaignClaimIntent::getUserId, userId)
                    .eq(CampaignClaimIntent::getPlanId, planId)
                    .eq(CampaignClaimIntent::getInventoryId, inventoryId)
                    .eq(CampaignClaimIntent::getRequestId, requestId));
            if (raced != null && raced.getVoucherId() == null) {
                raced.setVoucherId(voucherId);
                intentMapper.updateById(raced);
            }
        }
    }

    private void recordConversion(String eventId, String type, long activityId, Long channelId, Long visitId,
                                  long userId, Long voucherId, Long settlementId, LocalDateTime occurredAt) {
        if (conversionMapper.selectCount(Wrappers.<CampaignConversion>lambdaQuery()
                .eq(CampaignConversion::getEventId, eventId)) > 0) {
            return;
        }
        CampaignConversion conversion = new CampaignConversion();
        conversion.setEventId(eventId);
        conversion.setActivityId(activityId);
        conversion.setChannelId(channelId);
        conversion.setVisitId(visitId);
        conversion.setUserId(userId);
        conversion.setVoucherId(voucherId);
        conversion.setSettlementId(settlementId);
        conversion.setEventType(type);
        conversion.setOccurredAt(occurredAt);
        try {
            conversionMapper.insert(conversion);
        } catch (DataIntegrityViolationException ignored) {
            return;
        }
        // 3A 级联瘦身：CLAIM 转化默认不额外发 campaign.conversion 审计事件（由开关控制），REDEEM/REFUND 低频事件照常发送。
        if (!"CLAIM".equals(type) || properties.getOutbox().isClaimConversionAuditEnabled()) {
            outboxStore.append("campaign:" + eventId, CONVERSION_EVENT, String.valueOf(activityId),
                    "{\"eventType\":\"" + type + "\",\"voucherId\":" + voucherId + "}");
        }
    }

    private Long pollAfterMsForStatus(String status) {
        if (!"RESERVED".equals(status) && !"PENDING".equals(status)) {
            return null;
        }
        OutboxPublisher publisher = outboxPublisherProvider == null ? null : outboxPublisherProvider.getIfAvailable();
        if (publisher == null) {
            return null;
        }
        long hint = publisher.recommendedPollAfterMs();
        return hint > 0 ? hint : null;
    }

    private static VoucherClaimService.AllocationClaimMeta toAllocationMeta(CampaignPageCache.PageSnapshot snapshot) {
        if (snapshot.planStatus() == null || snapshot.planMaxClaimsPerUser() == null
                || snapshot.planUsableFrom() == null || snapshot.planUsableUntil() == null
                || snapshot.inventoryStatus() == null || snapshot.maxClaimsPerUser() == null) {
            return null;
        }
        return new VoucherClaimService.AllocationClaimMeta(
                snapshot.merchantId(),
                snapshot.planStatus(),
                snapshot.planMaxClaimsPerUser(),
                snapshot.planUsableFrom(),
                snapshot.planUsableUntil(),
                snapshot.inventoryStatus(),
                snapshot.maxClaimsPerUser()
        );
    }

    private static ClaimTicketView toView(VoucherClaimService.ClaimReceipt ticket, Long pollAfterMs) {
        return new ClaimTicketView(
                ticket.requestId(), ticket.status(), ticket.voucherId(), ticket.coupon(), ticket.failureReason(), pollAfterMs);
    }

    private record PreparedClaim(
            long inventoryId,
            long merchantId,
            ClaimAttribution attribution,
            VoucherClaimService.AllocationClaimMeta meta,
            String newCustomerLockToken,
            VoucherClaimService.ClaimReceipt replayedReceipt
    ) {
    }
}
