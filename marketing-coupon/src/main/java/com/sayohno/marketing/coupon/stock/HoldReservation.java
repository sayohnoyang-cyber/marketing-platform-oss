package com.sayohno.marketing.coupon.stock;

/**
 * 投放预扣前置（reserve_offer_hold.lua）返回结果，承载预扣裁决与 K5 幂等快照。
 */
public record HoldReservation(
        String decision,
        int planSeq,
        int invSeq,
        Long ticketId,
        String state,
        Long voucherId,
        String failureReason,
        String couponJson
) {
    public boolean isReserved() {
        return StockDecision.RESERVED.equals(decision);
    }

    public boolean isReplay() {
        return StockDecision.REPLAY.equals(decision);
    }

    public boolean isConflict() {
        return StockDecision.CONFLICT.equals(decision);
    }

    public boolean isNeedsStock() {
        return StockDecision.NEEDS_STOCK.equals(decision);
    }

    public boolean isSoldOut() {
        return StockDecision.SOLD_OUT.equals(decision);
    }

    public boolean isQuotaExceeded() {
        return StockDecision.QUOTA_EXCEEDED.equals(decision);
    }
}
