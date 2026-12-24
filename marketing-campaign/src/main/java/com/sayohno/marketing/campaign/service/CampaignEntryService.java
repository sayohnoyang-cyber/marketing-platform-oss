package com.sayohno.marketing.campaign.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.campaign.ActivityPhase;
import com.sayohno.marketing.campaign.ActivityStatuses;
import com.sayohno.marketing.campaign.dao.entity.CampaignActivity;
import com.sayohno.marketing.campaign.dao.entity.CampaignChannel;
import com.sayohno.marketing.campaign.dao.entity.CampaignOffer;
import com.sayohno.marketing.campaign.dao.entity.CampaignReservation;
import com.sayohno.marketing.campaign.dao.entity.CampaignVisit;
import com.sayohno.marketing.campaign.dao.mapper.CampaignChannelMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignOfferMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignReservationMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignVisitMapper;
import com.sayohno.marketing.campaign.redis.CampaignRedisKeys;
import com.sayohno.marketing.campaign.web.dto.PersonalStateView;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.coupon.ClaimAttribution;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.hash.RequestHashes;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.coupon.service.OfferInventoryService;
import com.sayohno.marketing.coupon.service.OfferPlanService;
import com.sayohno.marketing.coupon.service.OfferPolicyRules;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import com.sayohno.marketing.shortlink.dao.entity.Link;
import com.sayohno.marketing.shortlink.service.LinkDirectoryService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 活动落地页访问、短链入口、预约、人群资格与访客凭证校验服务：
 * 1. /visit 与 /entry 签发含预生成雪花 visitId 的 HMAC-SHA256 无状态凭证，通过 CampaignVisitRecorder 异步批量落库；
 * 2. verifyCredential / requireVisit 走纯 CPU 验签（0 DB），匿名凭证（userId=0）默认走 Redis NX 单用户绑定并异步补写 userId；
 * 3. 活动/渠道/投放/券时间窗统一复用 CampaignPageCache 双层快照；
 * 4. 新客/会员人群资格接入 CampaignEligibilityCache 无库化缓存。
 */
@Service
public class CampaignEntryService {
    private static final DefaultRedisScript<Long> BIND_ANONYMOUS_VISIT = new DefaultRedisScript<>("""
            local owner = redis.call('GET', KEYS[1])
            if not owner then
                redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
                return 1
            end
            if owner == ARGV[1] then
                return 2
            end
            return 0
            """, Long.class);

    private final CampaignService campaignService;
    private final CampaignChannelMapper channelMapper;
    private final CampaignOfferMapper couponMapper;
    private final CampaignVisitMapper visitMapper;
    private final CampaignReservationMapper reservationMapper;
    private final LinkDirectoryService linkDirectoryService;
    private final OfferPlanService templateService;
    private final OfferInventoryService allocationService;
    private final VoucherClaimService claimService;
    private final CampaignPageCache pageCache;
    private final Clock clock;
    private final CampaignVisitCredential visitCredential;
    private final CampaignVisitRecorder visitRecorder;
    private final CampaignEligibilityCache eligibilityCache;
    private final ObjectProvider<OfferPlanMapper> offerPlanMapperProvider;
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final MarketingProperties properties;

    public CampaignEntryService(CampaignService campaignService,
                                CampaignChannelMapper channelMapper,
                                CampaignOfferMapper couponMapper,
                                CampaignVisitMapper visitMapper,
                                CampaignReservationMapper reservationMapper,
                                LinkDirectoryService linkDirectoryService,
                                OfferPlanService templateService,
                                OfferInventoryService allocationService,
                                VoucherClaimService claimService,
                                CampaignPageCache pageCache,
                                Clock clock) {
        this(campaignService, channelMapper, couponMapper, visitMapper, reservationMapper,
                linkDirectoryService, templateService, allocationService, claimService, pageCache, clock,
                null, null, null, null, null, new MarketingProperties());
    }

    @Autowired
    public CampaignEntryService(CampaignService campaignService,
                                CampaignChannelMapper channelMapper,
                                CampaignOfferMapper couponMapper,
                                CampaignVisitMapper visitMapper,
                                CampaignReservationMapper reservationMapper,
                                LinkDirectoryService linkDirectoryService,
                                OfferPlanService templateService,
                                OfferInventoryService allocationService,
                                VoucherClaimService claimService,
                                CampaignPageCache pageCache,
                                Clock clock,
                                CampaignVisitCredential visitCredential,
                                CampaignVisitRecorder visitRecorder,
                                CampaignEligibilityCache eligibilityCache,
                                ObjectProvider<OfferPlanMapper> offerPlanMapperProvider,
                                ObjectProvider<StringRedisTemplate> redisProvider,
                                MarketingProperties properties) {
        this.campaignService = campaignService;
        this.channelMapper = channelMapper;
        this.couponMapper = couponMapper;
        this.visitMapper = visitMapper;
        this.reservationMapper = reservationMapper;
        this.linkDirectoryService = linkDirectoryService;
        this.templateService = templateService;
        this.allocationService = allocationService;
        this.claimService = claimService;
        this.pageCache = pageCache;
        this.clock = clock;
        this.properties = properties == null ? new MarketingProperties() : properties;
        this.visitCredential = visitCredential != null ? visitCredential : new CampaignVisitCredential(this.properties, clock);
        this.visitRecorder = visitRecorder;
        this.eligibilityCache = eligibilityCache;
        this.offerPlanMapperProvider = offerPlanMapperProvider;
        this.redisProvider = redisProvider;
    }

    /**
     * 读取活动双层缓存快照（命中 L1 Caffeine 时 0 DB + 0 Redis）；活动不存在时抛出 NOT_FOUND。
     */
    public CampaignPageCache.PageSnapshot loadActivitySnapshot(long activityId) {
        CampaignPageCache.PageSnapshot snapshot = pageCache.getOrLoad(activityId, () -> loadPageSnapshot(activityId));
        if (snapshot == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
        }
        return snapshot;
    }

    public Map<String, Object> visit(long activityId, String channelCode, String visitorId, boolean recordVisit) {
        return visit(activityId, channelCode, visitorId, recordVisit, null);
    }

    public Map<String, Object> visit(long activityId, String channelCode, String visitorId, boolean recordVisit, Long userId) {
        CampaignPageCache.PageSnapshot snapshot = loadActivitySnapshot(activityId);
        return renderFromSnapshot(snapshot, channelCode, visitorId, recordVisit, userId);
    }

    public Map<String, Object> warmPageCache(long activityId) {
        campaignService.requireOwned(activityId);
        return pageCache.warm(activityId, () -> loadPageSnapshot(activityId));
    }

    public Map<String, Object> entry(String shortUri, String channelCode, String visitorId, boolean recordVisit) {
        return entry(shortUri, channelCode, visitorId, recordVisit, null);
    }

    public Map<String, Object> entry(String shortUri, String channelCode, String visitorId, boolean recordVisit, Long userId) {
        Link link = linkDirectoryService.findByShortUri(shortUri);
        if (link == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "短链不存在");
        }
        CampaignActivity activity = campaignService.findByMainLink(link.getId());
        CampaignChannel channel = null;
        if (activity == null) {
            channel = channelMapper.selectOne(Wrappers.<CampaignChannel>lambdaQuery()
                    .eq(CampaignChannel::getLinkId, link.getId())
                    .last("LIMIT 1"));
            if (channel == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "这条短链没有对应的活动");
            }
            activity = campaignService.requireReadable(channel.getActivityId());
        }
        String blocked = entryBlock(activity, link, channelCode);
        Long channelId = null;
        String source = "DIRECT";
        if (blocked == null && channelCode != null && !channelCode.isBlank()) {
            channel = channelMapper.selectOne(Wrappers.<CampaignChannel>lambdaQuery()
                    .eq(CampaignChannel::getActivityId, activity.getId())
                    .eq(CampaignChannel::getChannelCode, channelCode));
            if (channel == null) {
                blocked = "渠道不存在";
            } else if (channel.getStatus() == null || channel.getStatus() != 1) {
                blocked = "渠道已停用";
            } else {
                channelId = channel.getId();
                source = channel.getName();
            }
        } else if (blocked == null && channel != null && activity.getMainLinkId() == null) {
            if (channel.getStatus() == null || channel.getStatus() != 1) {
                blocked = "渠道已停用";
            } else {
                channelId = channel.getId();
                source = channel.getName();
            }
        }
        LocalDateTime now = LocalDateTime.now(clock);
        ActivityPhase phase = campaignService.phase(activity);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("activityId", activity.getId());
        body.put("phase", phase.name());
        body.put("serverTime", now.toString());
        body.put("source", blocked == null ? source : "UNAVAILABLE");
        body.put("action", action(activity, blocked));
        body.put("reason", blocked == null ? "" : blocked);
        if (phase == ActivityPhase.DRAFT) {
            return body;
        }
        body.put("name", activity.getName());
        body.put("startTime", activity.getStartTime().toString());
        body.put("endTime", activity.getEndTime().toString());
        CampaignOffer linked = couponMapper.selectOne(Wrappers.<CampaignOffer>lambdaQuery()
                .eq(CampaignOffer::getActivityId, activity.getId()));
        if (linked != null) {
            body.put("planId", linked.getPlanId());
            body.putAll(templateService.publicOffer(linked.getPlanId(), activity.getMerchantId()));
            if (linked.getInventoryId() != null) {
                OfferInventory allocation = allocationService.find(linked.getInventoryId());
                body.put("quantity", allocation.getQuantity());
                body.put("claimed", allocation.getClaimedCount());
                body.put("maxClaimsPerUser", allocation.getMaxClaimsPerUser());
            }
        }
        if (recordVisit && blocked == null && !"ENDED".equals(body.get("action"))) {
            issueVisitCredential(body, activity.getId(), channelId, userId, visitorId, now);
        }
        return body;
    }

    @Transactional
    public CampaignReservation reserve(long userId, long activityId, String credential) {
        VerifiedVisit visit = verifyCredential(activityId, credential, userId);
        CampaignActivity activity = campaignService.requireReadable(activityId);
        if (!campaignService.phase(activity).reservationOpen()) {
            throw new BizException(ErrorCode.CONFLICT, "当前不在预约时间");
        }
        // 预约阶段前置校验活动人群资格，避免不符合条件的用户白预约并污染开场峰值预测。
        String eligibilityReason = eligibilityFailure(activity, userId);
        if (eligibilityReason != null) {
            throw new BizException(ErrorCode.VALIDATION, eligibilityReason);
        }
        CampaignReservation existing = reservationMapper.selectOne(Wrappers.<CampaignReservation>lambdaQuery()
                .eq(CampaignReservation::getActivityId, activityId)
                .eq(CampaignReservation::getUserId, userId));
        LocalDateTime now = LocalDateTime.now(clock);
        if (existing == null) {
            CampaignReservation created = new CampaignReservation();
            created.setActivityId(activityId);
            created.setUserId(userId);
            created.setChannelId(visit.channelId());
            created.setStatus(ActivityStatuses.RESERVED);
            created.setReservedAt(now);
            reservationMapper.insert(created);
            return created;
        }
        existing.setStatus(ActivityStatuses.RESERVED);
        existing.setChannelId(visit.channelId());
        existing.setReservedAt(now);
        existing.setCancelledAt(null);
        reservationMapper.updateById(existing);
        return existing;
    }

    @Transactional
    public CampaignReservation cancelReservation(long userId, long activityId) {
        CampaignReservation existing = reservationMapper.selectOne(Wrappers.<CampaignReservation>lambdaQuery()
                .eq(CampaignReservation::getActivityId, activityId)
                .eq(CampaignReservation::getUserId, userId)
                .eq(CampaignReservation::getStatus, ActivityStatuses.RESERVED));
        if (existing == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "没有有效预约");
        }
        existing.setStatus(ActivityStatuses.RESERVATION_CANCELLED);
        existing.setCancelledAt(LocalDateTime.now(clock));
        reservationMapper.updateById(existing);
        return existing;
    }

    public long activeReservations(long activityId) {
        campaignService.requireOwned(activityId);
        Long count = reservationMapper.selectCount(Wrappers.<CampaignReservation>lambdaQuery()
                .eq(CampaignReservation::getActivityId, activityId)
                .eq(CampaignReservation::getStatus, ActivityStatuses.RESERVED));
        return count == null ? 0 : count;
    }

    public PersonalStateView getPersonalState(long activityId, long userId) {
        CampaignPageCache.PageSnapshot snapshot = loadActivitySnapshot(activityId);
        boolean reserved = reservationMapper.selectCount(Wrappers.<CampaignReservation>lambdaQuery()
                .eq(CampaignReservation::getActivityId, activityId)
                .eq(CampaignReservation::getUserId, userId)
                .eq(CampaignReservation::getStatus, ActivityStatuses.RESERVED)) > 0;
        long claimed = snapshot.inventoryId() == null ? 0
                : claimService.receivedCount(userId, snapshot.inventoryId());
        String eligibilityReason = eligibilityFailure(snapshot.activityType(), snapshot.merchantId(), userId);
        return new PersonalStateView(reserved, claimed, eligibilityReason == null, eligibilityReason == null ? "" : eligibilityReason);
    }

    public String eligibilityFailure(CampaignActivity activity, long userId) {
        return eligibilityFailure(activity.getActivityType(), activity.getMerchantId(), userId);
    }

    public String eligibilityFailure(String activityType, long merchantId, long userId) {
        if (eligibilityCache != null) {
            return eligibilityCache.checkEligibilityFailure(activityType, merchantId, userId);
        }
        if ("新客领取活动".equals(activityType) && claimService.hasMerchantVoucher(userId, merchantId)) {
            return "本活动仅限新用户参与";
        }
        if ("会员专享活动".equals(activityType) && !claimService.hasRedeemedMerchantVoucher(userId, merchantId)) {
            return "本活动仅限已有核销记录的会员参与";
        }
        return null;
    }

    @Transactional
    public void identifyVisitor(long activityId, String credential, long userId) {
        verifyCredential(activityId, credential, userId);
    }

    /**
     * 校验访问凭证（优先 HMAC 无状态纯 CPU 验签，0 DB；匿名凭证默认 Redis NX 单用户绑定并异步回写 userId）。
     */
    public VerifiedVisit verifyCredential(long activityId, String credential, long userId) {
        if (credential == null || credential.isBlank()) {
            throw new BizException(ErrorCode.VALIDATION, "缺少访问凭证");
        }
        if (visitCredential.isSignedFormat(credential)) {
            CampaignVisitCredential.ParsedCredential parsed = visitCredential.verify(credential);
            if (parsed.activityId() != activityId) {
                throw new BizException(ErrorCode.CONFLICT, "访问凭证不属于这场活动");
            }
            LocalDateTime now = LocalDateTime.now(clock);
            if (!now.isBefore(parsed.expireAt())) {
                throw new BizException(ErrorCode.CONFLICT, "访问凭证已过期");
            }
            if (parsed.userId() != null && parsed.userId() > 0) {
                if (!parsed.userId().equals(userId)) {
                    throw new BizException(ErrorCode.CONFLICT, "访问凭证已绑定其他用户");
                }
            } else {
                bindAnonymousVisit(parsed, userId, now);
            }
            return new VerifiedVisit(
                    parsed.visitId(),
                    parsed.activityId(),
                    parsed.channelId(),
                    parsed.visitorId(),
                    userId,
                    parsed.visitedAt(),
                    parsed.expireAt()
            );
        }
        CampaignVisit legacy = requireLegacyVisitFromDb(activityId, credential, userId);
        return new VerifiedVisit(
                legacy.getId(),
                legacy.getActivityId(),
                legacy.getChannelId(),
                legacy.getVisitorId(),
                userId,
                legacy.getVisitedAt(),
                legacy.getExpireAt()
        );
    }

    public CampaignVisit requireVisit(long activityId, String credential, long userId) {
        VerifiedVisit verified = verifyCredential(activityId, credential, userId);
        CampaignVisit visit = new CampaignVisit();
        visit.setId(verified.visitId());
        visit.setActivityId(verified.activityId());
        visit.setChannelId(verified.channelId());
        visit.setVisitorId(verified.visitorId());
        visit.setUserId(verified.userId());
        visit.setVisitedAt(verified.visitedAt());
        visit.setExpireAt(verified.expireAt());
        visit.setValidFlag(1);
        return visit;
    }

    private void bindAnonymousVisit(CampaignVisitCredential.ParsedCredential parsed, long userId, LocalDateTime now) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis != null && properties.getCampaign().isAnonymousCredentialRedisBind()) {
            long ttlSec = Math.max(1L, Duration.between(now, parsed.expireAt()).getSeconds());
            Long result;
            try {
                result = redis.execute(
                        BIND_ANONYMOUS_VISIT,
                        List.of(CampaignRedisKeys.visitBind(parsed.visitId())),
                        String.valueOf(userId),
                        String.valueOf(ttlSec)
                );
            } catch (RuntimeException exception) {
                throw new BizException(ErrorCode.CONFLICT, "访问凭证校验服务暂不可用，请刷新页面重试");
            }
            if (Long.valueOf(0L).equals(result)) {
                throw new BizException(ErrorCode.CONFLICT, "访问凭证已绑定其他用户");
            }
            if (Long.valueOf(1L).equals(result) && visitRecorder != null) {
                visitRecorder.recordUserBinding(
                        parsed.visitId(), parsed.activityId(), parsed.channelId(),
                        parsed.visitorId(), userId, parsed.visitedAt(), parsed.expireAt());
            }
            return;
        }
        // 无 Redis 单测或关闭 Redis 绑定时，走 DB 侧单用户绑定校验，保持与既有单测一致。
        CampaignVisit row = visitMapper.selectById(parsed.visitId());
        if (row != null) {
            if (row.getUserId() == null) {
                if (visitMapper.bindUserIfNull(parsed.visitId(), userId, now) == 0) {
                    CampaignVisit raced = visitMapper.selectById(parsed.visitId());
                    if (raced != null && raced.getUserId() != null && !raced.getUserId().equals(userId)) {
                        throw new BizException(ErrorCode.CONFLICT, "访问凭证已绑定其他用户");
                    }
                }
            } else if (!row.getUserId().equals(userId)) {
                throw new BizException(ErrorCode.CONFLICT, "访问凭证已绑定其他用户");
            }
        } else if (visitRecorder != null) {
            visitRecorder.recordUserBinding(
                    parsed.visitId(), parsed.activityId(), parsed.channelId(),
                    parsed.visitorId(), userId, parsed.visitedAt(), parsed.expireAt());
        }
    }

    private CampaignVisit requireLegacyVisitFromDb(long activityId, String credential, long userId) {
        CampaignVisit visit = visitMapper.selectOne(Wrappers.<CampaignVisit>lambdaQuery()
                .eq(CampaignVisit::getVisitTokenHash, RequestHashes.sha256(credential)));
        if (visit == null || visit.getValidFlag() == null || visit.getValidFlag() != 1) {
            throw new BizException(ErrorCode.CONFLICT, "访问凭证无效");
        }
        if (!visit.getActivityId().equals(activityId)) {
            throw new BizException(ErrorCode.CONFLICT, "访问凭证不属于这场活动");
        }
        if (!LocalDateTime.now(clock).isBefore(visit.getExpireAt())) {
            throw new BizException(ErrorCode.CONFLICT, "访问凭证已过期");
        }
        if (visit.getUserId() == null) {
            visit.setUserId(userId);
            visitMapper.updateById(visit);
        } else if (!visit.getUserId().equals(userId)) {
            throw new BizException(ErrorCode.CONFLICT, "访问凭证已绑定其他用户");
        }
        return visit;
    }

    private void issueVisitCredential(Map<String, Object> body,
                                      long activityId,
                                      Long channelId,
                                      Long userId,
                                      String visitorId,
                                      LocalDateTime now) {
        LocalDateTime expireAt = now.plusMinutes(30);
        long visitId = visitRecorder != null ? visitRecorder.nextVisitId() : com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        String raw = visitCredential.sign(visitId, activityId, channelId, userId, visitorId, now, expireAt);
        CampaignVisit visit = new CampaignVisit();
        visit.setId(visitId);
        visit.setVisitTokenHash(RequestHashes.sha256(raw));
        visit.setActivityId(activityId);
        visit.setChannelId(channelId);
        visit.setVisitorId(visitorId);
        visit.setUserId(userId);
        visit.setVisitedAt(now);
        visit.setExpireAt(expireAt);
        visit.setValidFlag(1);
        if (visitRecorder != null) {
            visitRecorder.record(visit);
        } else {
            visitMapper.insert(visit);
        }
        body.put("credential", raw);
        body.put("credentialExpireAt", expireAt.toString());
    }

    private CampaignPageCache.PageSnapshot loadPageSnapshot(long activityId) {
        CampaignActivity activity;
        try {
            activity = campaignService.requireReadable(activityId);
        } catch (BizException exception) {
            if (exception.getErrorCode() == ErrorCode.NOT_FOUND) {
                return null;
            }
            throw exception;
        }
        Integer linkEnableStatus = null;
        if (activity.getMainLinkId() != null) {
            Link link = linkDirectoryService.findExisting(activity.getMainLinkId());
            if (link != null) {
                linkEnableStatus = link.getEnableStatus() == null ? 0 : link.getEnableStatus();
            }
        }
        CampaignOffer linked = couponMapper.selectOne(Wrappers.<CampaignOffer>lambdaQuery()
                .eq(CampaignOffer::getActivityId, activityId));
        Long planId = null;
        Long inventoryId = null;
        Integer quantity = null;
        Integer claimed = null;
        Integer maxClaimsPerUser = null;
        Map<String, Object> publicOffer = Map.of();
        OfferPlanStatus planStatus = null;
        LocalDateTime planUsableFrom = null;
        LocalDateTime planUsableUntil = null;
        Integer planMaxClaimsPerUser = null;
        IssuerScope planIssuerScope = null;
        InventoryStatus inventoryStatus = null;
        if (linked != null) {
            planId = linked.getPlanId();
            publicOffer = templateService.publicOffer(linked.getPlanId(), activity.getMerchantId());
            OfferPlanMapper planMapper = offerPlanMapperProvider == null ? null : offerPlanMapperProvider.getIfAvailable();
            if (planMapper != null) {
                OfferPlan plan = planMapper.selectById(planId);
                if (plan != null) {
                    planStatus = plan.getStatus();
                    planUsableFrom = plan.getUsableFrom();
                    planUsableUntil = plan.getUsableUntil();
                    planMaxClaimsPerUser = OfferPolicyRules.maxClaimsPerUser(plan.getClaimPolicy());
                    planIssuerScope = plan.getIssuerScope();
                }
            } else {
                Object statusObj = publicOffer.get("couponStatus");
                if (statusObj instanceof OfferPlanStatus status) {
                    planStatus = status;
                }
                Object endObj = publicOffer.get("couponValidEndTime");
                if (endObj instanceof LocalDateTime end) {
                    planUsableUntil = end;
                }
            }
            if (linked.getInventoryId() != null) {
                inventoryId = linked.getInventoryId();
                OfferInventory allocation = allocationService.find(inventoryId);
                quantity = allocation.getQuantity();
                claimed = allocation.getClaimedCount();
                maxClaimsPerUser = allocation.getMaxClaimsPerUser();
                inventoryStatus = allocation.getStatus();
            }
        }
        Map<String, CampaignPageCache.ChannelSnapshot> channelMap = new LinkedHashMap<>();
        for (CampaignChannel ch : channelMapper.selectList(Wrappers.<CampaignChannel>lambdaQuery()
                .eq(CampaignChannel::getActivityId, activityId))) {
            channelMap.put(ch.getChannelCode(), new CampaignPageCache.ChannelSnapshot(
                    ch.getId(), ch.getChannelCode(), ch.getName(), ch.getStatus() == null ? 0 : ch.getStatus()));
        }
        return new CampaignPageCache.PageSnapshot(
                activity.getId(), activity.getMerchantId(), activity.getName(), activity.getActivityType(),
                activity.getStatus(), activity.getVersion(),
                activity.getWarmupStartTime(), activity.getStartTime(), activity.getEndTime(),
                activity.getMainLinkId(), activity.getMainEnabled(), linkEnableStatus,
                planId, inventoryId, quantity, claimed, maxClaimsPerUser,
                publicOffer, channelMap,
                planStatus, planUsableFrom, planUsableUntil, planMaxClaimsPerUser, planIssuerScope, inventoryStatus);
    }

    private Map<String, Object> renderFromSnapshot(CampaignPageCache.PageSnapshot snapshot, String channelCode,
                                                   String visitorId, boolean recordVisit, Long userId) {
        LocalDateTime now = LocalDateTime.now(clock);
        ActivityPhase phase = ActivityPhase.of(snapshot.status(), snapshot.warmupStartTime(),
                snapshot.startTime(), snapshot.endTime(), now);
        String blocked = snapshotBlock(phase, channelCode);
        Long channelId = null;
        String source = "DIRECT";
        if (blocked == null && channelCode != null && !channelCode.isBlank()) {
            CampaignPageCache.ChannelSnapshot ch = snapshot.channels() == null ? null : snapshot.channels().get(channelCode);
            if (ch == null) {
                blocked = "渠道不存在";
            } else if (ch.status() != 1) {
                blocked = "渠道已停用";
            } else {
                channelId = ch.id();
                source = ch.name();
            }
        }
        Integer quantity = snapshot.quantity();
        Integer claimed = snapshot.claimed();
        if (snapshot.inventoryId() != null && quantity != null) {
            Integer liveRemaining = pageCache.readLiveRemaining(snapshot.planId(), snapshot.inventoryId());
            if (liveRemaining != null) {
                claimed = Math.max(0, quantity - liveRemaining);
            }
        }
        String actionValue = snapshotAction(phase, blocked, snapshot.inventoryId(), quantity, claimed);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("activityId", snapshot.activityId());
        body.put("phase", phase.name());
        body.put("serverTime", now.toString());
        body.put("source", blocked == null ? source : "UNAVAILABLE");
        body.put("action", actionValue);
        body.put("reason", blocked == null ? "" : blocked);
        if (phase == ActivityPhase.DRAFT) {
            return body;
        }
        body.put("name", snapshot.name());
        body.put("activityType", snapshot.activityType() == null ? "优惠券推广活动" : snapshot.activityType());
        body.put("startTime", snapshot.startTime().toString());
        body.put("endTime", snapshot.endTime().toString());
        if (snapshot.planId() != null) {
            body.put("planId", snapshot.planId());
            if (snapshot.publicOffer() != null) {
                body.putAll(snapshot.publicOffer());
            }
            if (snapshot.inventoryId() != null) {
                body.put("quantity", quantity);
                body.put("claimed", claimed);
                body.put("maxClaimsPerUser", snapshot.maxClaimsPerUser());
            }
        }
        if (recordVisit && blocked == null && !"ENDED".equals(actionValue)) {
            issueVisitCredential(body, snapshot.activityId(), channelId, userId, visitorId, now);
        }
        return body;
    }

    private static String snapshotBlock(ActivityPhase phase, String channelCode) {
        if (channelCode != null && !channelCode.isBlank() && !channelCode.matches("[A-Za-z0-9]{1,32}")) {
            return "渠道参数不合法";
        }
        if (phase == ActivityPhase.OFFLINE) return "活动已下线";
        if (phase == ActivityPhase.CANCELLED) return "活动已终止";
        if (phase == ActivityPhase.PAUSED) return "活动已暂停";
        if (phase == ActivityPhase.DRAFT) return "活动还没发布";
        return null;
    }

    private static String snapshotAction(ActivityPhase phase, String blocked, Long inventoryId, Integer quantity, Integer claimed) {
        if (blocked != null) return "UNAVAILABLE";
        if (phase == ActivityPhase.ENDED) return "ENDED";
        if (phase == ActivityPhase.WARMUP) return "RESERVE";
        if (phase == ActivityPhase.LIVE) {
            if (inventoryId == null || quantity == null || claimed == null) return "SOLD_OUT";
            return claimed < quantity ? "CLAIM" : "SOLD_OUT";
        }
        return "UNAVAILABLE";
    }

    private String entryBlock(CampaignActivity activity, Link link, String channelCode) {
        if (channelCode != null && !channelCode.isBlank() && !channelCode.matches("[A-Za-z0-9]{1,32}")) {
            return "渠道参数不合法";
        }
        boolean mainOff = activity.getMainLinkId() != null && (activity.getMainEnabled() == null || activity.getMainEnabled() != 1
                || link.getEnableStatus() == null || link.getEnableStatus() != 0);
        if (mainOff) {
            return "主链已停用";
        }
        ActivityPhase phase = campaignService.phase(activity);
        if (phase == ActivityPhase.OFFLINE) return "活动已下线";
        if (phase == ActivityPhase.CANCELLED) return "活动已终止";
        if (phase == ActivityPhase.PAUSED) return "活动已暂停";
        if (phase == ActivityPhase.DRAFT) return "活动还没发布";
        return null;
    }

    private String action(CampaignActivity activity, String blocked) {
        if (blocked != null) return "UNAVAILABLE";
        ActivityPhase phase = campaignService.phase(activity);
        if (phase == ActivityPhase.ENDED) return "ENDED";
        if (phase == ActivityPhase.WARMUP) return "RESERVE";
        if (phase == ActivityPhase.LIVE) {
            CampaignOffer coupon = couponMapper.selectOne(Wrappers.<CampaignOffer>lambdaQuery()
                    .eq(CampaignOffer::getActivityId, activity.getId()));
            if (coupon == null || coupon.getInventoryId() == null) {
                return "SOLD_OUT";
            }
            OfferInventory allocation = allocationService.find(coupon.getInventoryId());
            return allocation.getClaimedCount() < allocation.getQuantity() ? "CLAIM" : "SOLD_OUT";
        }
        return "UNAVAILABLE";
    }

    /**
     * 经过 HMAC 验签与用户归属校验的轻量访问视图，可直接转换为 ClaimAttribution 透传给领券域。
     */
    public record VerifiedVisit(
            long visitId,
            long activityId,
            Long channelId,
            String visitorId,
            long userId,
            LocalDateTime visitedAt,
            LocalDateTime expireAt
    ) {
        public ClaimAttribution toClaimAttribution() {
            return new ClaimAttribution(activityId, channelId, visitId, visitorId, visitedAt, expireAt);
        }
    }
}
