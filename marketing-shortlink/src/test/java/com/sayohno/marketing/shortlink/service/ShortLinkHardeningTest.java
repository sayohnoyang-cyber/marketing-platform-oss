package com.sayohno.marketing.shortlink.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.outbox.InboxGuard;
import com.sayohno.marketing.common.outbox.OutboxEvent;
import com.sayohno.marketing.common.outbox.OutboxStore;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.shortlink.bloom.BloomReadPolicy;
import com.sayohno.marketing.shortlink.dao.entity.Link;
import com.sayohno.marketing.shortlink.dao.entity.LinkStatsDaily;
import com.sayohno.marketing.shortlink.dao.entity.LinkStatsVisitor;
import com.sayohno.marketing.shortlink.dao.mapper.LinkAccessLogMapper;
import com.sayohno.marketing.shortlink.dao.mapper.LinkMapper;
import com.sayohno.marketing.shortlink.dao.mapper.LinkStatsDailyMapper;
import com.sayohno.marketing.shortlink.dao.mapper.LinkStatsVisitorMapper;
import com.sayohno.marketing.shortlink.mq.StatsApplyProbe;
import com.sayohno.marketing.shortlink.mq.VisitStatsHandler;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.LocalDateTime;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ShortLinkHardeningTest {

    @Test
    void validateOriginBlocksLoopbackPrivateCloudMetadataAndMalformedUrls() {
        MarketingProperties properties = new MarketingProperties();
        properties.getShortlink().setPublicBaseUrl("http://127.0.0.1:9100");
        LinkDirectoryService service = new LinkDirectoryService(
                null, null, null, null, null, properties, null, null, null);

        // 合法公网目标与非私网 IP 允许放行
        assertDoesNotThrow(() -> service.validateOrigin("https://example.com/offer?from=sms#top"));
        assertDoesNotThrow(() -> service.validateOrigin("https://172.32.0.1/promo"));
        // 本地联调/测试中与 publicBaseUrl 同源的活动落地页 (/a/{id}) 允许放行
        assertDoesNotThrow(() -> service.validateOrigin("http://127.0.0.1:9100/a/123"));

        // 回环、私网、云元数据、IPv6 内网、编码绕过、非法字符、userInfo、无 host 必须全部拦截
        String[] blocked = {
                "javascript:alert(1)",
                "http:///no-host",
                "https://example.com@127.0.0.1/admin",
                "https://example.com/bad\\path",
                "http://localhost/admin",
                "http://sub.localhost/test",
                "http://127.0.0.1/secret",
                "http://127.0.0.1:9100/admin",
                "http://127.0.0.1:8080/a/123",
                "http://[::1]/",
                "http://10.0.0.1/internal",
                "http://172.16.0.1/internal",
                "http://172.31.255.254/internal",
                "http://192.168.1.1/router",
                "http://169.254.169.254/latest/meta-data/",
                "http://[fc00::1]/ula",
                "http://[fe80::1]/link-local",
                "http://[::ffff:127.0.0.1]/mapped",
                "http://[::ffff:169.254.169.254]/mapped-meta",
                "http://2130706433/",
                "http://0x7f000001/",
                "http://0177.0.0.1/"
        };
        for (String url : blocked) {
            BizException ex = assertThrows(BizException.class, () -> service.validateOrigin(url), "应拦截地址: " + url);
            assertEquals(ErrorCode.VALIDATION, ex.getErrorCode());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void redirectServiceUsesTrustForwardedAndSurvivesStatsFailure() {
        LinkMapper linkMapper = mock(LinkMapper.class);
        MarketingProperties properties = new MarketingProperties();
        properties.getShortlink().setPublicBaseUrl("http://127.0.0.1:9100");
        properties.getShortlink().setTrustForwarded(true);

        ObjectProvider<RedissonClient> redisson = mock(ObjectProvider.class);
        ObjectProvider<StringRedisTemplate> redis = mock(ObjectProvider.class);
        OutboxStore outboxStore = mock(OutboxStore.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));

        Link link = new Link();
        link.setId(9L);
        link.setDomain("go.example.com");
        link.setShortUri("abc123");
        link.setFullShortUrl("go.example.com/s/abc123");
        link.setOriginUrl("https://example.com/landing");
        link.setEnableStatus(0);
        link.setDelTime(0L);
        link.setValidDate(LocalDateTime.now().plusDays(1));

        when(linkMapper.selectOne(any())).thenReturn(link);
        // 模拟 Outbox 统计写入故障，重定向必须正常返回而不中断
        doThrow(new RuntimeException("模拟数据库不可用"))
                .when(outboxStore).append(anyString(), anyString(), anyString(), anyString());

        RedirectService service = new RedirectService(
                linkMapper, properties, new BloomReadPolicy(), redisson, redis, outboxStore, new ObjectMapper(), txManager);

        Link resolved = service.resolve("abc123", "visitor-1", true, "go.example.com", "https");
        assertEquals("https://example.com/landing", resolved.getOriginUrl());
        verify(outboxStore).append(anyString(), eq(RedirectService.VISIT_EVENT), eq("9"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void visitStatsHandlerIgnoresConcurrentVisitorUniqueKeyConflict() {
        InboxGuard inboxGuard = mock(InboxGuard.class);
        doAnswer(invocation -> {
            Consumer<OutboxEvent> consumer = invocation.getArgument(2);
            consumer.accept(invocation.getArgument(1));
            return null;
        }).when(inboxGuard).once(eq("shortlink-stats"), any(OutboxEvent.class), any(Consumer.class));

        LinkAccessLogMapper accessLogMapper = mock(LinkAccessLogMapper.class);
        LinkStatsDailyMapper dailyMapper = mock(LinkStatsDailyMapper.class);
        LinkStatsVisitorMapper visitorMapper = mock(LinkStatsVisitorMapper.class);
        ObjectProvider<StatsApplyProbe> probe = mock(ObjectProvider.class);

        when(visitorMapper.selectCount(any())).thenReturn(0L);
        doThrow(new DataIntegrityViolationException("uk_visitor_day"))
                .when(visitorMapper).insert(any(LinkStatsVisitor.class));

        LinkStatsDaily existingDaily = new LinkStatsDaily();
        existingDaily.setId(77L);
        when(dailyMapper.selectOne(any())).thenReturn(existingDaily);

        VisitStatsHandler handler = new VisitStatsHandler(
                inboxGuard, accessLogMapper, dailyMapper, visitorMapper, new ObjectMapper(), probe);

        OutboxEvent event = new OutboxEvent();
        event.setEventId("evt-dup-1");
        event.setEventType(RedirectService.VISIT_EVENT);
        event.setPayload("{\"linkId\":9,\"visitorId\":\"v-1\",\"occurredAt\":\"2026-05-01T12:00:00\"}");

        assertDoesNotThrow(() -> handler.handle(event));
        // 并发冲突后 uvDelta 必须降为 0，仅增加 PV 而不重复加 UV
        verify(dailyMapper).add(eq(77L), eq(0), any(LocalDateTime.class));
    }
}
