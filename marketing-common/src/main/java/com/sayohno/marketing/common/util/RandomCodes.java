package com.sayohno.marketing.common.util;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Base62 随机短码生成工具，供短链后缀、分组编号与活动渠道码复用。
 */
public final class RandomCodes {
    private static final char[] BASE62_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();

    private RandomCodes() {
    }

    public static String base62(int size) {
        return base62("", size);
    }

    public static String base62(String prefix, int size) {
        String safePrefix = prefix == null ? "" : prefix;
        StringBuilder builder = new StringBuilder(safePrefix.length() + Math.max(size, 0));
        builder.append(safePrefix);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < size; i++) {
            builder.append(BASE62_ALPHABET[random.nextInt(BASE62_ALPHABET.length)]);
        }
        return builder.toString();
    }
}
