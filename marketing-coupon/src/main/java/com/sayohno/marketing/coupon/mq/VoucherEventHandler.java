package com.sayohno.marketing.coupon.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.coupon.ClaimAttribution;
import com.sayohno.marketing.common.outbox.InboxGuard;
import com.sayohno.marketing.common.outbox.OutboxEvent;
import com.sayohno.marketing.common.outbox.OutboxHandler;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import com.sayohno.marketing.coupon.service.VoucherRedemptionService;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Set;

@Component
public class VoucherEventHandler implements OutboxHandler {
    private static final Set<String> TYPES = Set.of(
            VoucherClaimService.CLAIM_EVENT,
            VoucherClaimService.ASYNC_CLAIM_EVENT,
            VoucherRedemptionService.REDEEM_EVENT,
            VoucherRedemptionService.REFUND_EVENT
    );
    private final InboxGuard inboxGuard;
    private final VoucherClaimService claimService;
    private final ObjectMapper objectMapper;

    public VoucherEventHandler(InboxGuard inboxGuard, VoucherClaimService claimService, ObjectMapper objectMapper) {
        this.inboxGuard = inboxGuard;
        this.claimService = claimService;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean supports(String eventType) {
        return TYPES.contains(eventType);
    }

    @Override
    public String consumerGroup() {
        return "marketing-coupon-consumer";
    }

    @Override
    public void handle(OutboxEvent event) {
        if (VoucherClaimService.ASYNC_CLAIM_EVENT.equals(event.getEventType())) {
            // 异步领券落库自身具备 claim_ticket 状态机强幂等守卫，使用 Fast 路径跳过前置 isSeen 查询，
            // 脱离外层事务执行，瞬时异常直接抛出不写 Inbox 保留重试资格，终态完成后单次 INSERT IGNORE 登记 Inbox。
            inboxGuard.onceWithoutOuterTxFast("coupon-event", event, this::dispatchAsyncClaim);
            return;
        }
        inboxGuard.once("coupon-event", event, received -> {
            try {
                JsonNode payload = objectMapper.readTree(received.getPayload());
                if (payload.path("voucherId").asLong(0) <= 0) {
                    throw new IllegalArgumentException("优惠券事件缺少 voucherId");
                }
            } catch (IllegalArgumentException exception) {
                throw exception;
            } catch (Exception exception) {
                throw new IllegalArgumentException("优惠券事件载荷无法解析", exception);
            }
        });
    }

    private void dispatchAsyncClaim(OutboxEvent received) {
        JsonNode payload;
        try {
            payload = objectMapper.readTree(received.getPayload());
        } catch (Exception exception) {
            throw new IllegalArgumentException("优惠券事件载荷无法解析", exception);
        }
        long requestRowId = payload.path("requestRowId").asLong(0);
        String token = payload.path("token").asText("");
        if (requestRowId <= 0) {
            throw new IllegalArgumentException("异步领券事件缺少 requestRowId");
        }
        ClaimAttribution attribution = parseAttribution(payload);
        claimService.completeAsyncClaim(requestRowId, token, attribution);
    }

    private static ClaimAttribution parseAttribution(JsonNode payload) {
        Long activityId = nullableLong(payload, "activityId");
        Long channelId = nullableLong(payload, "channelId");
        Long visitId = nullableLong(payload, "visitId");
        String visitorId = nullableText(payload, "visitorId");
        LocalDateTime visitedAt = nullableDateTime(payload, "visitedAt");
        LocalDateTime visitExpireAt = nullableDateTime(payload, "visitExpireAt");
        if (activityId == null && channelId == null && visitId == null && visitorId == null) {
            return null;
        }
        return new ClaimAttribution(activityId, channelId, visitId, visitorId, visitedAt, visitExpireAt);
    }

    private static Long nullableLong(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asLong() : null;
    }

    private static String nullableText(JsonNode node, String field) {
        if (!node.hasNonNull(field)) {
            return null;
        }
        String text = node.get(field).asText();
        return text == null || text.isBlank() ? null : text;
    }

    private static LocalDateTime nullableDateTime(JsonNode node, String field) {
        String text = nullableText(node, field);
        return text == null ? null : LocalDateTime.parse(text);
    }
}
