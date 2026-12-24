package com.sayohno.marketing.common.outbox;

import java.util.List;

public interface OutboxTransport {
    void dispatch(OutboxEvent event);

    /**
     * 是否支持传输层批量发送（例如 RocketMQ 批量消息发送）；
     * 返回 false 时由 OutboxPublisher 按分片并发调用 dispatch(event)。
     */
    default boolean supportsBatchDispatch() {
        return false;
    }

    /**
     * 批量投递同一批已抢占事件；默认退化为逐条 dispatch。
     */
    default void dispatchBatch(List<OutboxEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        for (OutboxEvent event : events) {
            dispatch(event);
        }
    }
}
