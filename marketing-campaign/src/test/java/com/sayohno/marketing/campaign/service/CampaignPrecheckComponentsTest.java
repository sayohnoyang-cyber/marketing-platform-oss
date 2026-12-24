package com.sayohno.marketing.campaign.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sayohno.marketing.campaign.dao.entity.CampaignVisit;
import com.sayohno.marketing.campaign.dao.mapper.CampaignVisitMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.coupon.enums.InventoryStatus;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CampaignPrecheckComponentsTest {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void visitCredentialSignsVerifiesAndRejectsTampering() {
        MarketingProperties properties = new MarketingProperties();
        Clock clock = Clock.fixed(Instant.parse("2026-12-23T02:00:00Z"), SHANGHAI);
        CampaignVisitCredential codec = new CampaignVisitCredential(properties, clock);

        LocalDateTime visitedAt = LocalDateTime.now(clock);
        LocalDateTime expireAt = visitedAt.plusMinutes(30);
        String token = codec.sign(9001L, 101L, 202L, 303L, "visitor-xyz", visitedAt, expireAt);
        assertTrue(codec.isSignedFormat(token));

        CampaignVisitCredential.ParsedCredential parsed = codec.verify(token);
        assertEquals(9001L, parsed.visitId());
        assertEquals(101L, parsed.activityId());
        assertEquals(202L, parsed.channelId());
        assertEquals(303L, parsed.userId());
        assertEquals("visitor-xyz", parsed.visitorId());
        assertEquals(visitedAt.withNano(0), parsed.visitedAt());
        assertEquals(expireAt.withNano(0), parsed.expireAt());

        // 匿名与直达（channelId=null, userId=null）编码兼容
        String anonToken = codec.sign(9002L, 101L, null, null, "v-anon", visitedAt, expireAt);
        CampaignVisitCredential.ParsedCredential anonParsed = codec.verify(anonToken);
        assertNull(anonParsed.channelId());
        assertNull(anonParsed.userId());

        // 篡改签名必须拒绝
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("aa") ? "bb" : "aa");
        assertThrows(BizException.class, () -> codec.verify(tampered));
        assertFalse(codec.isSignedFormat("legacy-hex-token"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pageCacheUsesL1WithRedisCachesNegativeMissAndHandlesInvalidation() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redis);

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        CampaignPageCache cache = new CampaignPageCache(redisProvider, mapper);

        LocalDateTime now = LocalDateTime.now().withNano(0);
        CampaignPageCache.PageSnapshot snapshot = new CampaignPageCache.PageSnapshot(
                501L, 10L, "秒杀专场", "优惠券推广活动", 1, 1,
                now.minusHours(1), now, now.plusHours(2),
                null, 1, 0,
                88L, 99L, 100, 0, 2,
                Map.of("couponName", "立减券"),
                Map.of("wx", new CampaignPageCache.ChannelSnapshot(77L, "wx", "微信", 1)),
                OfferPlanStatus.OPEN, now.minusDays(1), now.plusDays(1), 5, IssuerScope.MERCHANT, InventoryStatus.OPEN
        );
        AtomicInteger loads = new AtomicInteger();
        // 首次未命中（含 Singleflight 双重检查共 2 次 Redis GET）写入 L1+L2，后续多次读取全部命中 L1，0 次新增 Redis GET
        CampaignPageCache.PageSnapshot first = cache.getOrLoad(501L, () -> {
            loads.incrementAndGet();
            return snapshot;
        });
        CampaignPageCache.PageSnapshot second = cache.getOrLoad(501L, () -> {
            loads.incrementAndGet();
            return snapshot;
        });
        CampaignPageCache.PageSnapshot third = cache.getOrLoad(501L, () -> {
            loads.incrementAndGet();
            return snapshot;
        });
        assertEquals(1, loads.get());
        assertEquals(OfferPlanStatus.OPEN, second.planStatus());
        assertEquals(5, third.planMaxClaimsPerUser());
        assertNotNull(second.findChannelById(77L));
        verify(valueOps, times(2)).get("campaign:page:501");

        // 收到跨节点失效广播后再次读取应重新加载
        cache.handleInvalidation("501");
        cache.getOrLoad(501L, () -> {
            loads.incrementAndGet();
            return first;
        });
        assertEquals(2, loads.get());

        // 不存在的活动命中 5 秒负缓存，不重复穿透 loader
        AtomicInteger missLoads = new AtomicInteger();
        assertNull(cache.getOrLoad(999999L, () -> {
            missLoads.incrementAndGet();
            return null;
        }));
        assertNull(cache.getOrLoad(999999L, () -> {
            missLoads.incrementAndGet();
            return null;
        }));
        assertEquals(1, missLoads.get());
    }

    @Test
    void visitRecorderBatchesAsyncInsertsAndBackfillsIdempotently() {
        CampaignVisitMapper mapper = mock(CampaignVisitMapper.class);
        MarketingProperties properties = new MarketingProperties();
        properties.getRedis().setEnabled(true);
        properties.getCampaign().setAsyncVisitRecord(true);
        properties.getCampaign().setVisitBatchSize(50);
        Clock clock = Clock.fixed(Instant.parse("2026-12-23T02:00:00Z"), SHANGHAI);

        CampaignVisitRecorder recorder = new CampaignVisitRecorder(mapper, properties, null, clock);
        try {
            assertTrue(recorder.isAsyncEnabled());
            CampaignVisit visit = new CampaignVisit();
            visit.setId(recorder.nextVisitId());
            visit.setVisitTokenHash("a".repeat(64));
            visit.setActivityId(10L);
            visit.setVisitorId("v1");
            visit.setVisitedAt(LocalDateTime.now(clock));
            visit.setExpireAt(LocalDateTime.now(clock).plusMinutes(30));
            recorder.record(visit);
            assertEquals(1, recorder.getQueueSize());
            assertEquals(1, recorder.flushPendingVisits());
            assertEquals(0, recorder.getQueueSize());
            verify(mapper, times(1)).insertIgnoreBatch(anyList());

            when(mapper.insertIgnoreOne(any())).thenReturn(0);
            recorder.backfillVisitIfAbsent(12345L, 10L, null, "v1", 88L, LocalDateTime.now(clock), LocalDateTime.now(clock).plusMinutes(30));
            verify(mapper, times(1)).bindUserIfNull(eq(12345L), eq(88L), any());
        } finally {
            recorder.shutdownVisitQueue();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void eligibilityCacheCachesIrreversibleOldCustomerInL1AndManagesNewLock() {
        VoucherClaimService claimService = mock(VoucherClaimService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redis);

        when(hashOps.entries("campaign:elig:u:10:100")).thenReturn(Map.of("c", "1", "r", "0"));
        CampaignEligibilityCache cache = new CampaignEligibilityCache(claimService, redisProvider);

        // 老客命中 L2 后写入 L1，第二次拦截 0 Redis + 0 DB
        assertEquals("本活动仅限新用户参与", cache.checkEligibilityFailure("新客领取活动", 10L, 100L));
        assertEquals("本活动仅限新用户参与", cache.checkEligibilityFailure("新客领取活动", 10L, 100L));
        verify(hashOps, times(1)).entries("campaign:elig:u:10:100");

        // 核销/退券失效 L2
        cache.invalidateUser(10L, 100L);
        verify(redis).delete("campaign:elig:u:10:100");

        // 新客锁抢占与 CAS 释放
        when(redis.execute(any(), eq(List.of("campaign:elig:newlock:10:200")), anyString(), anyString())).thenReturn(1L);
        assertTrue(cache.tryAcquireNewCustomerLock(10L, 200L, "1:2:req-1"));
        cache.releaseNewCustomerLock(10L, 200L, "1:2:req-1");
        verify(redis, times(1)).execute(any(), eq(List.of("campaign:elig:newlock:10:200")), eq("1:2:req-1"));
    }
}
