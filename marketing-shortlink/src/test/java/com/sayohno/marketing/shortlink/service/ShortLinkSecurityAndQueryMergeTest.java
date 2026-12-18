package com.sayohno.marketing.shortlink.service;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.exception.BizException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ShortLinkSecurityAndQueryMergeTest {

    @Test
    void queryMergePreservesFragmentAnchor() {
        assertEquals("https://example.com/shop?c=wx#section",
                QueryMerge.merge("https://example.com/shop#section", "c=wx"));
        assertEquals("https://example.com/shop?a=1&c=wx#section",
                QueryMerge.merge("https://example.com/shop?a=1#section", "?c=wx"));
        assertEquals("https://example.com/shop#section",
                QueryMerge.merge("https://example.com/shop#section", ""));
    }

    @Test
    void validateOriginBlocksPrivateLoopbackAndMalformedUrlsWhileAllowingPublicBase() {
        MarketingProperties properties = new MarketingProperties();
        properties.getShortlink().setPublicBaseUrl("http://127.0.0.1:9100");
        LinkDirectoryService service = new LinkDirectoryService(
                null, null, null, null, properties, null, null, null);

        // 允许合法公网地址与同源本地活动入口
        assertDoesNotThrow(() -> service.validateOrigin("https://example.com/promo?a=1#top"));
        assertDoesNotThrow(() -> service.validateOrigin("http://127.0.0.1:9100/a/42"));

        // 拦截回环、内网、云元数据与含认证信息的危险 URL
        assertThrows(BizException.class, () -> service.validateOrigin("http://localhost:8080/admin"));
        assertThrows(BizException.class, () -> service.validateOrigin("http://169.254.169.254/latest/meta-data/"));
        assertThrows(BizException.class, () -> service.validateOrigin("http://192.168.1.10/internal"));
        assertThrows(BizException.class, () -> service.validateOrigin("http://10.0.0.1/secret"));
        assertThrows(BizException.class, () -> service.validateOrigin("https://user:pass@example.com/path"));
        assertThrows(BizException.class, () -> service.validateOrigin("https://example.com/has space"));
        // 禁止短链目标指向本站 /s/ 短链路径，防止重定向死循环
        assertThrows(BizException.class, () -> service.validateOrigin("http://127.0.0.1:9100/s/abc123"));
    }
}
