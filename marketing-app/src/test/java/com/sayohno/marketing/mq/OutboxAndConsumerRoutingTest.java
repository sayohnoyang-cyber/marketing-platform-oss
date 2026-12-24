package com.sayohno.marketing.mq;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.outbox.OutboxEvent;
import com.sayohno.marketing.common.outbox.OutboxEventMapper;
import com.sayohno.marketing.common.outbox.OutboxHandler;
import com.sayohno.marketing.common.outbox.OutboxPublisher;
import com.sayohno.marketing.common.outbox.OutboxTransport;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 Outbox 批量抢占、按分片并发保序投递、批量发送降级以及 RocketMQ 消费组严格隔离路由。
 */
class OutboxAndConsumerRoutingTest {

    @Test
    void publishCycleBatchesClaimAndSentStatusUpdates() {
        OutboxEventMapper mapper = mock(OutboxEventMapper.class);
        OutboxTransport transport = mock(OutboxTransport.class);
        MarketingProperties properties = new MarketingProperties();
        properties.getOutbox().setBatchSize(10);
        properties.getOutbox().setMaxPerCycle(20);
        properties.getOutbox().setDispatchConcurrency(4);

        List<OutboxEvent> batch = List.of(event(1L, "e-1"), event(2L, "e-2"), event(3L, "e-3"));
        when(mapper.findDue(any(), any(), anyInt())).thenReturn(batch);
        when(mapper.claimBatch(anyList(), anyString(), any(), any())).thenReturn(3);
        when(mapper.markSentBatch(any(), any())).thenReturn(3);

        OutboxPublisher publisher = new OutboxPublisher(mapper, transport, properties);
        int delivered = publisher.publishCycle();

        assertEquals(3, delivered);
        verify(mapper, times(1)).claimBatch(eq(List.of(1L, 2L, 3L)), anyString(), any(), any());
        verify(mapper, never()).claim(anyLong(), any(), any());
        verify(mapper, never()).findClaimedIds(anyList(), anyString());
        verify(transport, times(3)).dispatch(any());
        verify(mapper, times(1)).markSentBatch(
                argThat(ids -> ids.size() == 3 && ids.containsAll(List.of(1L, 2L, 3L))),
                any(LocalDateTime.class));
        verify(mapper, never()).markSent(anyLong(), any());
        publisher.shutdown();

        // 验证当 markSentBatch 异常时自动降级为逐条 markSent，避免已投递消息重复发送。
        OutboxEventMapper fallbackMapper = mock(OutboxEventMapper.class);
        when(fallbackMapper.findDue(any(), any(), anyInt())).thenReturn(List.of(event(10L, "e-10"), event(11L, "e-11")));
        when(fallbackMapper.claimBatch(anyList(), anyString(), any(), any())).thenReturn(2);
        doThrow(new RuntimeException("batch update failed")).when(fallbackMapper).markSentBatch(any(), any());

        OutboxPublisher fallbackPublisher = new OutboxPublisher(fallbackMapper, transport, properties);
        int fallbackDelivered = fallbackPublisher.publishCycle();
        assertEquals(2, fallbackDelivered);
        verify(fallbackMapper, times(1)).markSent(eq(10L), any());
        verify(fallbackMapper, times(1)).markSent(eq(11L), any());
        fallbackPublisher.shutdown();
    }

    @Test
    void publishCycleFiltersPartiallyClaimedEventsUnderMultiInstanceContention() {
        OutboxEventMapper mapper = mock(OutboxEventMapper.class);
        OutboxTransport transport = mock(OutboxTransport.class);
        MarketingProperties properties = new MarketingProperties();
        properties.getOutbox().setBatchSize(10);
        properties.getOutbox().setMaxPerCycle(20);
        properties.getOutbox().setDispatchConcurrency(2);

        List<OutboxEvent> batch = List.of(event(1L, "e-1"), event(2L, "e-2"), event(3L, "e-3"));
        when(mapper.findDue(any(), any(), anyInt())).thenReturn(batch);
        // 模拟多实例竞争下仅抢占到 2 条中的 1、3
        when(mapper.claimBatch(anyList(), anyString(), any(), any())).thenReturn(2);
        when(mapper.findClaimedIds(eq(List.of(1L, 2L, 3L)), anyString())).thenReturn(List.of(1L, 3L));
        when(mapper.markSentBatch(any(), any())).thenReturn(2);

        OutboxPublisher publisher = new OutboxPublisher(mapper, transport, properties);
        int delivered = publisher.publishCycle();

        assertEquals(2, delivered);
        verify(mapper, times(1)).findClaimedIds(eq(List.of(1L, 2L, 3L)), anyString());
        verify(transport, times(2)).dispatch(any());
        verify(mapper, times(1)).markSentBatch(
                argThat(ids -> ids.size() == 2 && ids.containsAll(List.of(1L, 3L)) && !ids.contains(2L)),
                any(LocalDateTime.class));
        publisher.shutdown();
    }

    @Test
    void publishCycleDispatchesShardsWithPerUserOrderingAndIsolatedRetry() {
        OutboxEventMapper mapper = mock(OutboxEventMapper.class);
        OutboxTransport transport = mock(OutboxTransport.class);
        MarketingProperties properties = new MarketingProperties();
        properties.getOutbox().setBatchSize(10);
        properties.getOutbox().setMaxPerCycle(20);
        properties.getOutbox().setDispatchConcurrency(4);

        OutboxEvent u1First = event(101L, "e-u1-1", "{\"requestRowId\":101,\"userId\":7001}");
        OutboxEvent u1Fail = event(102L, "e-u1-2", "{\"requestRowId\":102,\"userId\":7001}");
        OutboxEvent u1Third = event(103L, "e-u1-3", "{\"requestRowId\":103,\"userId\":7001}");
        OutboxEvent u2Only = event(201L, "e-u2-1", "{\"requestRowId\":201,\"userId\":7002}");

        when(mapper.findDue(any(), any(), anyInt())).thenReturn(List.of(u1First, u1Fail, u1Third, u2Only));
        when(mapper.claimBatch(anyList(), anyString(), any(), any())).thenReturn(4);
        when(mapper.markSentBatch(any(), any())).thenReturn(3);

        List<Long> u1Order = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            OutboxEvent ev = invocation.getArgument(0);
            if (ev.getId() == 101L || ev.getId() == 102L || ev.getId() == 103L) {
                u1Order.add(ev.getId());
            }
            if (ev.getId() == 102L) {
                throw new IllegalStateException("simulated transient failure");
            }
            return null;
        }).when(transport).dispatch(any());

        OutboxPublisher publisher = new OutboxPublisher(mapper, transport, properties);
        int delivered = publisher.publishCycle();

        assertEquals(3, delivered);
        // 同一用户严格按原序列串行执行，且中间单条失败不阻断后续消息
        assertEquals(List.of(101L, 102L, 103L), u1Order);
        verify(mapper, times(1)).markRetry(eq(102L), any(), any(), eq("simulated transient failure"), anyInt());
        verify(mapper, times(1)).markSentBatch(
                argThat(ids -> ids.size() == 3 && ids.containsAll(List.of(101L, 103L, 201L)) && !ids.contains(102L)),
                any(LocalDateTime.class));
        publisher.shutdown();
    }

    @Test
    void publishCycleUsesBatchTransportAndFallsBackPerEventOnFailure() {
        OutboxEventMapper mapper = mock(OutboxEventMapper.class);
        OutboxTransport batchTransport = mock(OutboxTransport.class);
        when(batchTransport.supportsBatchDispatch()).thenReturn(true);

        MarketingProperties properties = new MarketingProperties();
        properties.getOutbox().setBatchSize(10);
        properties.getOutbox().setMaxPerCycle(20);

        List<OutboxEvent> events = List.of(event(1L, "b-1"), event(2L, "b-2"));
        when(mapper.findDue(any(), any(), anyInt())).thenReturn(events);
        when(mapper.claimBatch(anyList(), anyString(), any(), any())).thenReturn(2);
        when(mapper.markSentBatch(any(), any())).thenReturn(2);

        // 成功路径：直接批量发送，不逐条 dispatch
        OutboxPublisher okPublisher = new OutboxPublisher(mapper, batchTransport, properties);
        assertEquals(2, okPublisher.publishCycle());
        verify(batchTransport, times(1)).dispatchBatch(eq(events));
        verify(batchTransport, never()).dispatch(any());
        okPublisher.shutdown();

        // 批量发送异常降级：逐条隔离失败，仅成功条入 markSentBatch
        OutboxEventMapper fallbackMapper = mock(OutboxEventMapper.class);
        OutboxTransport flakyBatch = mock(OutboxTransport.class);
        when(flakyBatch.supportsBatchDispatch()).thenReturn(true);
        doThrow(new IllegalStateException("broker batch timeout")).when(flakyBatch).dispatchBatch(anyList());
        doThrow(new IllegalStateException("bad payload")).when(flakyBatch).dispatch(argThat(ev -> ev.getId() == 2L));
        when(fallbackMapper.findDue(any(), any(), anyInt())).thenReturn(events);
        when(fallbackMapper.claimBatch(anyList(), anyString(), any(), any())).thenReturn(2);
        when(fallbackMapper.markSentBatch(any(), any())).thenReturn(1);

        OutboxPublisher flakyPublisher = new OutboxPublisher(fallbackMapper, flakyBatch, properties);
        assertEquals(1, flakyPublisher.publishCycle());
        verify(fallbackMapper, times(1)).markRetry(eq(2L), any(), any(), eq("bad payload"), anyInt());
        verify(fallbackMapper, times(1)).markSentBatch(argThat(ids -> ids.equals(List.of(1L))), any());
        assertTrue(flakyPublisher.recommendedPollAfterMs() == 0L);
        flakyPublisher.shutdown();
    }

    @Test
    void consumeRoutesStrictlyByConsumerGroup() {
        AtomicInteger couponHits = new AtomicInteger();
        AtomicInteger conversionHits = new AtomicInteger();
        OutboxHandler couponHandler = new OutboxHandler() {
            @Override
            public boolean supports(String eventType) {
                return "coupon.claim".equals(eventType);
            }

            @Override
            public String consumerGroup() {
                return "marketing-coupon-consumer";
            }

            @Override
            public void handle(OutboxEvent event) {
                couponHits.incrementAndGet();
            }
        };
        OutboxHandler conversionHandler = new OutboxHandler() {
            @Override
            public boolean supports(String eventType) {
                return "coupon.claim".equals(eventType);
            }

            @Override
            public String consumerGroup() {
                return "marketing-campaign-conversion-consumer";
            }

            @Override
            public void handle(OutboxEvent event) {
                conversionHits.incrementAndGet();
            }
        };

        RocketOutboxConsumer consumer = new RocketOutboxConsumer(
                new MarketingProperties(),
                List.of(couponHandler, conversionHandler),
                mock(OutboxPublisher.class));

        MessageExt message = new MessageExt();
        message.setKeys("evt-1");
        message.setTags("coupon.claim");
        message.setBody("{}".getBytes(StandardCharsets.UTF_8));

        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,
                consumer.consume("marketing-coupon-consumer", List.of(message)));
        assertEquals(1, couponHits.get());
        assertEquals(0, conversionHits.get());

        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,
                consumer.consume("marketing-campaign-conversion-consumer", List.of(message)));
        assertEquals(1, couponHits.get());
        assertEquals(1, conversionHits.get());

        assertEquals(ConsumeConcurrentlyStatus.RECONSUME_LATER,
                consumer.consume("marketing-unknown-consumer", List.of(message)));
        assertEquals(1, couponHits.get());
        assertEquals(1, conversionHits.get());
    }

    private static OutboxEvent event(long id, String eventId) {
        return event(id, eventId, "{}");
    }

    private static OutboxEvent event(long id, String eventId, String payload) {
        OutboxEvent event = new OutboxEvent();
        event.setId(id);
        event.setEventId(eventId);
        event.setEventType("coupon.claim");
        event.setAggregateId(String.valueOf(id));
        event.setPayload(payload);
        return event;
    }
}
