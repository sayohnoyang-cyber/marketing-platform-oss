package com.sayohno.marketing.shortlink.service;

import java.nio.charset.StandardCharsets;

public final class QueryMerge {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private QueryMerge() {
    }

    /**
     * 将请求查询串安全合并到目标地址中：
     * 1. 若目标地址包含 #fragment，则将新参数拼接在 #fragment 之前，避免参数落入锚点失效；
     * 2. 对原始 query 中非法字符和残缺百分号编码进行转义，防止 URI.create 抛出 500 异常。
     */
    public static String merge(String origin, String query) {
        if (origin == null || origin.isBlank()) {
            throw new IllegalArgumentException("落地页不能为空");
        }
        String sanitized = sanitizeQuery(query);
        if (sanitized.isEmpty()) {
            return origin;
        }
        int hashIndex = origin.indexOf('#');
        String base = hashIndex >= 0 ? origin.substring(0, hashIndex) : origin;
        String fragment = hashIndex >= 0 ? origin.substring(hashIndex) : "";
        return base + (base.contains("?") ? "&" : "?") + sanitized + fragment;
    }

    /**
     * 净化原始查询字符串，剔除控制字符并对非 RFC 3986 query 合法字符及不完整百分号序列进行 UTF-8 编码。
     */
    public static String sanitizeQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return "";
        }
        String cleaned = rawQuery.charAt(0) == '?' ? rawQuery.substring(1) : rawQuery;
        if (cleaned.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder(cleaned.length());
        for (int i = 0; i < cleaned.length(); i++) {
            char ch = cleaned.charAt(i);
            // 丢弃 CR/LF 等控制字符，防止响应头注入
            if (ch <= 0x1F || ch == 0x7F) {
                continue;
            }
            if (ch == '%') {
                if (i + 2 < cleaned.length()
                        && isHex(cleaned.charAt(i + 1))
                        && isHex(cleaned.charAt(i + 2))) {
                    out.append(ch).append(cleaned.charAt(i + 1)).append(cleaned.charAt(i + 2));
                    i += 2;
                } else {
                    out.append("%25");
                }
                continue;
            }
            if (isAllowedQueryChar(ch)) {
                out.append(ch);
            } else {
                byte[] utf8 = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
                for (byte b : utf8) {
                    out.append('%')
                            .append(HEX[(b >> 4) & 0xF])
                            .append(HEX[b & 0xF]);
                }
            }
        }
        return out.toString();
    }

    private static boolean isAllowedQueryChar(char ch) {
        return (ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9')
                || ch == '-' || ch == '.' || ch == '_' || ch == '~'
                || ch == '!' || ch == '$' || ch == '&' || ch == '\''
                || ch == '(' || ch == ')' || ch == '*' || ch == '+'
                || ch == ',' || ch == ';' || ch == '=' || ch == ':'
                || ch == '@' || ch == '/' || ch == '?';
    }

    private static boolean isHex(char ch) {
        return (ch >= '0' && ch <= '9')
                || (ch >= 'A' && ch <= 'F')
                || (ch >= 'a' && ch <= 'f');
    }
}
