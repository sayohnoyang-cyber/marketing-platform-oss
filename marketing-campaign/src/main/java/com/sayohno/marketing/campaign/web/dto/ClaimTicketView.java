package com.sayohno.marketing.campaign.web.dto;

import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 异步领券受理与查单结果强类型视图。
 */
public record ClaimTicketView(
        String requestId,
        String status,
        Long voucherId,
        IssuedVoucher coupon,
        String failureReason,
        Long pollAfterMs
) {
    public ClaimTicketView(String requestId, String status, Long voucherId, IssuedVoucher coupon, String failureReason) {
        this(requestId, status, voucherId, coupon, failureReason, null);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("status", status);
        body.put("voucherId", voucherId);
        body.put("coupon", coupon);
        body.put("failureReason", failureReason);
        if (pollAfterMs != null && pollAfterMs > 0) {
            body.put("pollAfterMs", pollAfterMs);
        }
        return body;
    }
}
