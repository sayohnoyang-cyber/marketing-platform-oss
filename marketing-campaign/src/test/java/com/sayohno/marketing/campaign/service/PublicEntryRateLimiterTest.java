package com.sayohno.marketing.campaign.service;

import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PublicEntryRateLimiterTest {

    @Test
    void enforcesPerClientWindowAndIsolatesDifferentClients() {
        PublicEntryRateLimiter limiter = new PublicEntryRateLimiter(null, 3);
        assertDoesNotThrow(() -> limiter.checkAllowed("entry", "198.51.100.10"));
        assertDoesNotThrow(() -> limiter.checkAllowed("entry", "198.51.100.10"));
        assertDoesNotThrow(() -> limiter.checkAllowed("entry", "198.51.100.10"));

        BizException limited = assertThrows(BizException.class,
                () -> limiter.checkAllowed("entry", "198.51.100.10"));
        assertEquals(ErrorCode.RATE_LIMITED, limited.getErrorCode());

        // 其他客户端不受限流影响
        assertDoesNotThrow(() -> limiter.checkAllowed("entry", "198.51.100.11"));
    }
}
