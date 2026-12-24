package com.sayohno.marketing.common.coupon;

import java.time.LocalDateTime;

/**
 * 领券归因与访问快照上下文：用于在 marketing-campaign 与 marketing-coupon 之间传递归因信息，
 * 并在异步消费落库时支持队列溢出场景下的幂等补录 campaign_visit。
 */
public record ClaimAttribution(
        Long activityId,
        Long channelId,
        Long visitId,
        String visitorId,
        LocalDateTime visitedAt,
        LocalDateTime visitExpireAt
) {
}
