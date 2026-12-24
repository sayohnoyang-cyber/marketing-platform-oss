package com.sayohno.marketing.mq;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.outbox.OutboxEvent;
import com.sayohno.marketing.common.outbox.OutboxTransport;
import jakarta.annotation.PreDestroy;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@Component
@ConditionalOnProperty(prefix = "marketing.mq", name = "enabled", havingValue = "true")
public class RocketOutboxTransport implements OutboxTransport {
    /** 单次批量发送消息体字节上限（900KB），预留充足余量避免触发 RocketMQ 默认 4MB 帧限制。 */
    private static final int MAX_BATCH_BYTES = 900 * 1024;
    private final MarketingProperties properties;
    private volatile DefaultMQProducer producer;

    public RocketOutboxTransport(MarketingProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean supportsBatchDispatch() {
        return true;
    }

    @Override
    public void dispatch(OutboxEvent event) {
        try {
            SendResult result = producer().send(toMessage(event));
            if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("RocketMQ 发送状态异常: " + (result == null ? "空结果" : result.getSendStatus()));
            }
        } catch (Exception exception) {
            throw new IllegalStateException("RocketMQ 发送失败: " + exception.getMessage(), exception);
        }
    }

    @Override
    public void dispatchBatch(List<OutboxEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        if (events.size() == 1) {
            dispatch(events.get(0));
            return;
        }
        try {
            DefaultMQProducer mqProducer = producer();
            List<Message> chunk = new ArrayList<>(events.size());
            int chunkBytes = 0;
            for (OutboxEvent event : events) {
                Message message = toMessage(event);
                int estimatedSize = estimateMessageBytes(message);
                if (!chunk.isEmpty() && chunkBytes + estimatedSize > MAX_BATCH_BYTES) {
                    sendChunk(mqProducer, chunk);
                    chunk.clear();
                    chunkBytes = 0;
                }
                chunk.add(message);
                chunkBytes += estimatedSize;
            }
            if (!chunk.isEmpty()) {
                sendChunk(mqProducer, chunk);
            }
        } catch (Exception exception) {
            throw new IllegalStateException("RocketMQ 批量发送失败: " + exception.getMessage(), exception);
        }
    }

    private void sendChunk(DefaultMQProducer mqProducer, List<Message> chunk) throws Exception {
        SendResult result = chunk.size() == 1 ? mqProducer.send(chunk.get(0)) : mqProducer.send(chunk);
        if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
            throw new IllegalStateException("RocketMQ 批量发送状态异常: " + (result == null ? "空结果" : result.getSendStatus()));
        }
    }

    private Message toMessage(OutboxEvent event) {
        byte[] body = (event.getPayload() == null ? "{}" : event.getPayload()).getBytes(StandardCharsets.UTF_8);
        return new Message(properties.getMq().getTopic(), event.getEventType(), event.getEventId(), body);
    }

    private static int estimateMessageBytes(Message message) {
        int bodyLen = message.getBody() == null ? 0 : message.getBody().length;
        return bodyLen + 256;
    }

    private DefaultMQProducer producer() throws Exception {
        if (producer == null) {
            synchronized (this) {
                if (producer == null) {
                    DefaultMQProducer created = new DefaultMQProducer("marketing-outbox");
                    created.setNamesrvAddr(properties.getMq().getNameServer());
                    created.start();
                    producer = created;
                }
            }
        }
        return producer;
    }

    @PreDestroy
    public void shutdown() {
        if (producer != null) {
            producer.shutdown();
        }
    }
}
