package com.sayohno.marketing.campaign.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.campaign.ActivityStatuses;
import com.sayohno.marketing.campaign.dao.entity.CampaignActivity;
import com.sayohno.marketing.campaign.dao.entity.CampaignOffer;
import com.sayohno.marketing.campaign.dao.mapper.CampaignActivityMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignChannelMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignClaimIntentMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignConversionMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignOfferMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignReservationMapper;
import com.sayohno.marketing.campaign.dao.mapper.CampaignVisitMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.context.UserRole;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.outbox.OutboxStore;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import com.sayohno.marketing.coupon.service.OfferInventoryService;
import com.sayohno.marketing.coupon.service.OfferPlanService;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import com.sayohno.marketing.identity.service.MerchantAccessService;
import com.sayohno.marketing.shortlink.service.LinkDirectoryService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CampaignResilienceTest {

    @BeforeAll
    static void initMybatisLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, CampaignActivity.class);
        TableInfoHelper.initTableInfo(assistant, CampaignOffer.class);
    }

    @Test
    void publicEntryRateLimiterBlocksFloodInLocalMode() {
        MarketingProperties properties = new MarketingProperties();
        properties.getRedis().setEnabled(false);
        PublicEntryRateLimiter limiter = new PublicEntryRateLimiter(null, properties, 2);

        limiter.checkEntry("192.0.2.10");
        limiter.checkEntry("192.0.2.10");
        BizException ex = assertThrows(BizException.class, () -> limiter.checkEntry("192.0.2.10"));
        assertEquals(ErrorCode.RATE_LIMITED, ex.getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void pageCacheFollowsCacheAsideAndSupportsEvict() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);

        CampaignPageCache pageCache = new CampaignPageCache(provider, new ObjectMapper());

        // 命中缓存时不触发 loader 且不重复写入
        when(ops.get("campaign:page:88:2")).thenReturn("{\"activityId\":88,\"name\":\"缓存活动\"}");
        AtomicInteger loads = new AtomicInteger();
        Map<String, Object> hit = pageCache.view(88L, 2, () -> {
            loads.incrementAndGet();
            return Map.of("activityId", 88L, "name", "数据库活动");
        });
        assertEquals(0, loads.get());
        assertEquals("缓存活动", hit.get("name"));
        verify(ops, never()).set(eq("campaign:page:88:2"), anyString(), any(Duration.class));

        // 未命中时回源并回填 Redis
        when(ops.get("campaign:page:88:3")).thenReturn(null);
        Map<String, Object> miss = pageCache.view(88L, 3, () -> {
            loads.incrementAndGet();
            return Map.of("activityId", 88L, "name", "最新活动");
        });
        assertEquals(1, loads.get());
        assertEquals("最新活动", miss.get("name"));
        verify(ops).set(eq("campaign:page:88:3"), anyString(), eq(Duration.ofMinutes(5)));

        // 主动失效删除对应键
        pageCache.evict(88L, 3);
        verify(redis).delete("campaign:page:88:3");
    }

    @Test
    @SuppressWarnings("unchecked")
    void cancelDisablesMainLinkAndEvictsCaches() {
        CampaignActivityMapper activityMapper = mock(CampaignActivityMapper.class);
        CampaignOfferMapper offerMapper = mock(CampaignOfferMapper.class);
        OfferPlanService planService = mock(OfferPlanService.class);
        OfferInventoryService inventoryService = mock(OfferInventoryService.class);
        CampaignPublishService publishService = mock(CampaignPublishService.class);
        LinkDirectoryService linkDirectoryService = mock(LinkDirectoryService.class);
        MerchantAccessService merchantAccessService = mock(MerchantAccessService.class);
        CampaignReservationMapper reservationMapper = mock(CampaignReservationMapper.class);
        CampaignPageCache pageCache = mock(CampaignPageCache.class);
        ObjectProvider<CampaignPageCache> pageCacheProvider = mock(ObjectProvider.class);
        when(pageCacheProvider.getIfAvailable()).thenReturn(pageCache);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        Clock clock = Clock.fixed(Instant.parse("2026-05-01T10:00:00Z"), ZoneOffset.UTC);

        CampaignService service = new CampaignService(
                activityMapper, offerMapper, planService, inventoryService, publishService,
                linkDirectoryService, merchantAccessService, reservationMapper, clock, pageCacheProvider, publisher);

        when(merchantAccessService.requireMerchant()).thenReturn(CurrentUser.builder()
                .userId(1L).username("m").merchantId(10L).roles(Set.of(UserRole.USER, UserRole.OWNER)).build());

        CampaignActivity activity = new CampaignActivity();
        activity.setId(50L);
        activity.setMerchantId(10L);
        activity.setName("大促活动");
        activity.setStatus(ActivityStatuses.PUBLISHED);
        activity.setMainEnabled(1);
        activity.setMainLinkId(900L);
        activity.setVersion(4);
        activity.setEndTime(LocalDateTime.of(2026, 5, 2, 0, 0));

        when(activityMapper.selectById(50L)).thenReturn(activity);
        when(activityMapper.update(eq(null), any())).thenReturn(1);
        when(offerMapper.selectList(any())).thenReturn(List.of());

        CampaignActivity cancelled = service.cancel(50L);
        assertEquals(ActivityStatuses.CANCELLED, cancelled.getStatus());
        assertEquals(0, cancelled.getMainEnabled());
        assertEquals(5, cancelled.getVersion());
        verify(linkDirectoryService).updateLink(900L, null, activity.getEndTime(), 1);
        verify(pageCache).evict(50L, 4);
        verify(pageCache).evict(50L, 5);
        verify(publisher).publishEvent(new CampaignStateChangedEvent(50L));

        // 已终止活动禁止重新开启主链
        BizException ex = assertThrows(BizException.class, () -> service.setMainEnabled(50L, true));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void asyncClaimAttributionFailureDoesNotOverwriteSuccessStatus() {
        CampaignService campaignService = mock(CampaignService.class);
        CampaignChannelMapper channelMapper = mock(CampaignChannelMapper.class);
        CampaignVisitMapper visitMapper = mock(CampaignVisitMapper.class);
        CampaignReservationMapper reservationMapper = mock(CampaignReservationMapper.class);
        CampaignOfferMapper offerMapper = mock(CampaignOfferMapper.class);
        CampaignClaimIntentMapper intentMapper = mock(CampaignClaimIntentMapper.class);
        CampaignConversionMapper conversionMapper = mock(CampaignConversionMapper.class);
        LinkDirectoryService linkDirectoryService = mock(LinkDirectoryService.class);
        VoucherClaimService claimService = mock(VoucherClaimService.class);
        OfferInventoryService inventoryService = mock(OfferInventoryService.class);
        MerchantAccessService merchantAccessService = mock(MerchantAccessService.class);
        MarketingProperties properties = new MarketingProperties();
        OutboxStore outboxStore = mock(OutboxStore.class);
        Clock clock = Clock.fixed(Instant.parse("2026-05-01T10:00:00Z"), ZoneOffset.UTC);
        OfferPlanService planService = mock(OfferPlanService.class);
        CampaignRateLimitService rateLimits = mock(CampaignRateLimitService.class);
        CampaignPageCache pageCache = mock(CampaignPageCache.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));

        CampaignFlowService flowService = new CampaignFlowService(
                campaignService, channelMapper, visitMapper, reservationMapper, offerMapper,
                intentMapper, conversionMapper, linkDirectoryService, claimService, inventoryService,
                merchantAccessService, properties, outboxStore, clock, planService, rateLimits, pageCache, txManager);
        try {
            IssuedVoucher voucher = new IssuedVoucher();
            voucher.setId(777L);
            when(claimService.persistAsyncClaim(eq(100L), eq(200L), eq(300L), any(), eq("req-1"), anyString(), anyInt(), anyInt()))
                    .thenReturn(voucher);
            // 模拟发券成功后的归因写入抛出数据库异常
            when(intentMapper.selectOne(any())).thenThrow(new RuntimeException("模拟归因表写入故障"));

            String ticketKey = "100:200:300:req-1";
            CampaignFlowService.AsyncClaimWork work = new CampaignFlowService.AsyncClaimWork(
                    100L, 10L, 200L, 300L, 1L, 2L, "req-1", "ck-1", 1, 1, ticketKey);
            flowService.processAsyncWork(work);

            CampaignOffer linked = new CampaignOffer();
            linked.setActivityId(10L);
            linked.setPlanId(200L);
            linked.setInventoryId(300L);
            when(offerMapper.selectOne(any())).thenReturn(linked);
            when(claimService.findClaimTicket(100L, 200L, 300L, "req-1"))
                    .thenReturn(new VoucherClaimService.ClaimReceipt("req-1", "SUCCESS", 777L, voucher));

            Map<String, Object> status = flowService.claimStatus(100L, 10L, 200L, "req-1");
            assertEquals("SUCCESS", status.get("status"));
            assertEquals(777L, status.get("voucherId"));
        } finally {
            flowService.shutdownAsyncWorkers();
        }
    }
}
