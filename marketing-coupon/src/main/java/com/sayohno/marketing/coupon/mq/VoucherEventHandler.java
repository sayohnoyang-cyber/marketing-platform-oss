package com.sayohno.marketing.coupon.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.outbox.InboxGuard;
import com.sayohno.marketing.common.outbox.OutboxEvent;
import com.sayohno.marketing.common.outbox.OutboxHandler;
import com.sayohno.marketing.coupon.service.VoucherClaimService;
import com.sayohno.marketing.coupon.service.VoucherRedemptionService;
import org.springframework.stereotype.Component;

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
    public void handle(OutboxEvent event) {
        if (VoucherClaimService.ASYNC_CLAIM_EVENT.equals(event.getEventType())) {
            // 解除 InboxGuard 外层事务对 completeAsyncClaim 的包裹：
            // 异步发券依赖“独立事务提交后再删 Redis Hold”以及“异常时补偿 Redis 并独立持久化 FAILED”，
            // 放到外层事务之外执行（completeAsyncClaim 自身已按票据状态严格幂等）后再登记 Inbox 消费记录，
            // 彻底消除提交前删 Hold 及异常 rollbackOnly 回滚 FAILED 状态的问题。
            JsonNode payload = parsePayload(event.getPayload());
            long requestRowId = payload.path("requestRowId").asLong(0);
            String token = payload.path("token").asText("");
            if (requestRowId <= 0) {
                throw new IllegalArgumentException("异步领券事件缺少 requestRowId");
            }
            claimService.completeAsyncClaim(requestRowId, token);
            inboxGuard.once("coupon-event", event, received -> {
            });
            return;
        }
        inboxGuard.once("coupon-event", event, received -> {
            JsonNode payload = parsePayload(received.getPayload());
            if (payload.path("voucherId").asLong(0) <= 0) {
                throw new IllegalArgumentException("优惠券事件缺少 voucherId");
            }
        });
    }

    private JsonNode parsePayload(String rawPayload) {
        try {
            return objectMapper.readTree(rawPayload);
        } catch (Exception exception) {
            throw new IllegalArgumentException("优惠券事件载荷无法解析", exception);
        }
    }
}
