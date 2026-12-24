package com.sayohno.marketing.common.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(prefix = "marketing.mq", name = "enabled", havingValue = "false", matchIfMissing = true)
public class LocalOutboxTransport implements OutboxTransport {
    private final List<OutboxHandler> handlers;

    public LocalOutboxTransport(List<OutboxHandler> handlers) {
        this.handlers = handlers;
    }

    @Override
    public void dispatch(OutboxEvent event) {
        int matched = 0;
        String eventType = event.getEventType();
        for (OutboxHandler handler : handlers) {
            if (handler.supports(eventType)) {
                matched++;
                handler.handle(event);
            }
        }
        if (matched == 0) {
            throw new IllegalStateException("没有消费者: " + eventType);
        }
    }
}
