package com.sayohno.marketing.coupon.stock;

/**
 * Redis K6（pending ZSet）在途预扣成员，编码格式为 "{userId}|{ticketId}|{rawRequestId}"。
 * 前两段为纯十进制数字，按 limit=3 分隔可无损还原包含冒号或竖线的原始 requestId。
 */
public record PendingHoldMember(long userId, long ticketId, String requestId) {

    public String encode() {
        return userId + "|" + ticketId + "|" + requestId;
    }

    public static String encode(long userId, long ticketId, String requestId) {
        return userId + "|" + ticketId + "|" + (requestId == null ? "" : requestId.trim());
    }

    public static PendingHoldMember parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("pending ZSet 成员不能为空");
        }
        String[] parts = raw.split("\\|", 3);
        if (parts.length < 3 || parts[2].isEmpty()) {
            throw new IllegalArgumentException("pending ZSet 成员格式不正确: " + raw);
        }
        return new PendingHoldMember(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2]);
    }
}
