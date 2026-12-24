package com.sayohno.marketing.coupon.stock;

/**
 * Redis K5（idem Hash）完整票据状态快照，供幂等前置短路、无库查单与 Sweeper 复核复用。
 */
public record CachedClaimState(
        String requestHash,
        String attrHash,
        String issuerScope,
        Long ticketId,
        String state,
        int planSeq,
        int invSeq,
        Long voucherId,
        String failureReason,
        String couponJson
) {
    public static final String STATE_HOLD = "H";
    public static final String STATE_RESERVED = "R";
    public static final String STATE_SUCCEEDED = "S";
    public static final String STATE_FAILED = "F";

    public boolean isHoldingOrReserved() {
        return STATE_HOLD.equals(state) || STATE_RESERVED.equals(state);
    }

    public boolean isSucceeded() {
        return STATE_SUCCEEDED.equals(state);
    }

    public boolean isFailed() {
        return STATE_FAILED.equals(state);
    }
}
