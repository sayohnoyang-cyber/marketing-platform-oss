package com.sayohno.marketing.common.outbox;

import com.sayohno.marketing.common.config.MarketingProperties;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxPublisherTest {

    @Test
    void drainDueProcessesMultipleBatchesAndStopsWhenExhausted() {
        OutboxEventMapper mapper = mock(OutboxEventMapper.class);
        OutboxTransport transport = mock(OutboxTransport.class);
        MarketingProperties properties = new MarketingProperties();
        OutboxPublisher publisher = new OutboxPublisher(mapper, transport, properties);

        OutboxEvent e1 = event(1L, "evt-1");
        OutboxEvent e2 = event(2L, "evt-2");
        OutboxEvent e3 = event(3L, "evt-3");

        when(mapper.findDue(any(LocalDateTime.class), any(LocalDateTime.class), eq(2)))
                .thenReturn(List.of(e1, e2))
                .thenReturn(List.of(e3));
        when(mapper.claim(anyLong(), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);

        int delivered = publisher.drainDue(2, 10);

        assertEquals(3, delivered);
        verify(mapper, times(2)).findDue(any(LocalDateTime.class), any(LocalDateTime.class), eq(2));
        verify(mapper, times(3)).markSent(anyLong(), any(LocalDateTime.class));
    }

    @Test
    void drainDueRespectsMaxBatchesCapToAvoidInfiniteLoop() {
        OutboxEventMapper mapper = mock(OutboxEventMapper.class);
        OutboxTransport transport = mock(OutboxTransport.class);
        MarketingProperties properties = new MarketingProperties();
        OutboxPublisher publisher = new OutboxPublisher(mapper, transport, properties);

        AtomicInteger seq = new AtomicInteger(1);
        when(mapper.findDue(any(LocalDateTime.class), any(LocalDateTime.class), eq(2)))
                .thenAnswer(inv -> List.of(event(seq.getAndIncrement(), "e-a"), event(seq.getAndIncrement(), "e-b")));
        when(mapper.claim(anyLong(), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);

        int delivered = publisher.drainDue(2, 3);

        assertEquals(6, delivered);
        verify(mapper, times(3)).findDue(any(LocalDateTime.class), any(LocalDateTime.class), eq(2));
    }

    @Test
    void publishDueMarksRetryWhenTransportThrowsRuntimeException() {
        OutboxEventMapper mapper = mock(OutboxEventMapper.class);
        OutboxTransport transport = mock(OutboxTransport.class);
        MarketingProperties properties = new MarketingProperties();
        properties.getOutbox().setMaxRetries(5);
        OutboxPublisher publisher = new OutboxPublisher(mapper, transport, properties);

        OutboxEvent failing = event(10L, "evt-fail");
        failing.setRetryCount(1);
        when(mapper.findDue(any(LocalDateTime.class), any(LocalDateTime.class), eq(10))).thenReturn(List.of(failing));
        when(mapper.claim(eq(10L), any(LocalDateTime.class), any(LocalDateTime.class))).thenReturn(1);
        doThrow(new IllegalStateException("MQ broker unavailable")).when(transport).dispatch(failing);

        int delivered = publisher.publishDue(10);

        assertEquals(0, delivered);
        verify(mapper).markRetry(eq(10L), any(LocalDateTime.class), any(LocalDateTime.class),
                contains("MQ broker unavailable"), eq(5));
    }

    private static OutboxEvent event(long id, String eventId) {
        OutboxEvent event = new OutboxEvent();
        event.setId(id);
        event.setEventId(eventId);
        event.setEventType("coupon.claim");
        event.setAggregateId("agg-" + id);
        event.setRetryCount(0);
        return event;
    }
}
