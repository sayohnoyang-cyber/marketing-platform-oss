package com.sayohno.marketing.common.outbox;

import com.sayohno.marketing.common.config.MarketingProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Component
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventMapper mapper;
    private final OutboxTransport transport;
    private final MarketingProperties properties;

    public OutboxPublisher(OutboxEventMapper mapper, OutboxTransport transport, MarketingProperties properties) {
        this.mapper = mapper;
        this.transport = transport;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${OUTBOX_PUBLISH_DELAY:2000}")
    public void scheduled() {
        if (properties.getOutbox().isPublishEnabled()) {
            // 单轮调度内小批次循环排空，突破单次 50 条的吞吐上限，同时用最大批次数兜底防死循环
            int batchSize = Math.max(1, properties.getOutbox().getBatchSize());
            int maxBatches = Math.max(1, properties.getOutbox().getMaxBatchesPerTick());
            drainDue(batchSize, maxBatches);
        }
    }

    /**
     * 在单轮调度中按小批次循环排空到期 Outbox 事件，直至队列排空、无抢占进展或达到批次数上限。
     */
    public int drainDue(int batchSize, int maxBatches) {
        int safeBatchSize = Math.max(1, batchSize);
        int safeMaxBatches = Math.max(1, maxBatches);
        int totalDelivered = 0;
        for (int round = 0; round < safeMaxBatches; round++) {
            BatchOutcome outcome = publishBatch(safeBatchSize);
            totalDelivered += outcome.delivered();
            // 拉取不足一整批或未成功抢占任何记录，说明暂无更多可立即投递的事件，提前结束本轮排空
            if (outcome.fetched() < safeBatchSize || outcome.claimed() == 0) {
                break;
            }
        }
        return totalDelivered;
    }

    public int publishDue(int limit) {
        return publishBatch(Math.max(1, limit)).delivered();
    }

    private BatchOutcome publishBatch(int limit) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime stale = now.minus(properties.getOutbox().getSendingLease());
        List<OutboxEvent> dueEvents = mapper.findDue(now, stale, limit);
        int claimed = 0;
        int delivered = 0;
        for (OutboxEvent event : dueEvents) {
            if (mapper.claim(event.getId(), now, stale) != 1) {
                continue;
            }
            claimed++;
            try {
                transport.dispatch(event);
                mapper.markSent(event.getId(), LocalDateTime.now());
                delivered++;
            } catch (RuntimeException exception) {
                String message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
                if (message.length() > 500) {
                    message = message.substring(0, 500);
                }
                int nextRetryCount = (event.getRetryCount() == null ? 0 : event.getRetryCount()) + 1;
                int maxRetries = properties.getOutbox().getMaxRetries();
                LocalDateTime failTime = LocalDateTime.now();
                LocalDateTime nextRetryAt = failTime.plus(properties.getOutbox().getRetryDelay());
                // 记录完整结构化错误日志与堆栈，避免吞掉投递异常掩盖故障
                log.error("Outbox 事件投递失败，已标记重试或死信。eventId={}, eventType={}, aggregateId={}, retryCount={}/{}, nextRetryAt={}",
                        event.getEventId(), event.getEventType(), event.getAggregateId(), nextRetryCount, maxRetries, nextRetryAt, exception);
                mapper.markRetry(event.getId(), failTime, nextRetryAt, message, maxRetries);
            }
        }
        return new BatchOutcome(dueEvents.size(), claimed, delivered);
    }

    public boolean replay(String eventId) {
        return mapper.reopen(eventId, LocalDateTime.now()) == 1;
    }

    public void markDead(String eventId, String error) {
        String message = error == null ? "死信" : error;
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        mapper.markDead(eventId, message, LocalDateTime.now());
    }

    private record BatchOutcome(int fetched, int claimed, int delivered) {
    }
}
