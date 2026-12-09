package com.sayohno.marketing.shortlink.service;

/**
 * 短链重定向查询参数合并工具。
 */
public final class QueryMerge {
    private QueryMerge() {
    }

    /**
     * 将访问短链时携带的查询参数安全拼接到目标落地页中：
     * 若目标地址包含 #fragment 锚点，查询参数必须插入在锚点之前，避免参数落入锚点失效。
     */
    public static String merge(String origin, String query) {
        if (origin == null || origin.isBlank()) {
            throw new IllegalArgumentException("落地页不能为空");
        }
        if (query == null || query.isBlank()) {
            return origin;
        }
        String cleaned = query.charAt(0) == '?' ? query.substring(1) : query;
        if (cleaned.isBlank()) {
            return origin;
        }
        int hashIndex = origin.indexOf('#');
        String base = hashIndex >= 0 ? origin.substring(0, hashIndex) : origin;
        String fragment = hashIndex >= 0 ? origin.substring(hashIndex) : "";
        return base + (base.contains("?") ? "&" : "?") + cleaned + fragment;
    }
}
