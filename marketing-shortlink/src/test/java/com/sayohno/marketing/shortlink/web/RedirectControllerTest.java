package com.sayohno.marketing.shortlink.web;

import com.sayohno.marketing.shortlink.service.QueryMerge;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RedirectControllerTest {
    @Test
    void localActivityKeepsTheVisitorsHostWithoutRewritingExternalDestinations() {
        String base = "http://127.0.0.1:9100";
        assertEquals("/a/123?c=wx", RedirectController.localActivityDestination(base + "/a/123?c=wx", base));
        assertEquals("/a/123?c=wx#top", RedirectController.localActivityDestination(base + "/a/123?c=wx#top", base));
        assertEquals("https://example.com/a/123", RedirectController.localActivityDestination("https://example.com/a/123", base));
        assertEquals(base + "/help", RedirectController.localActivityDestination(base + "/help", base));
        assertEquals("https://short.example/a/123", RedirectController.localActivityDestination("https://short.example/a/123", "https://short.example"));
    }

    @Test
    void queryMergePlacesParamsBeforeFragmentAndSanitizesUnsafeQueryChars() {
        assertEquals("https://example.com/p?c=wx#section", QueryMerge.merge("https://example.com/p#section", "c=wx"));
        assertEquals("https://example.com/p?a=1&c=wx#section", QueryMerge.merge("https://example.com/p?a=1#section", "c=wx"));

        // 包含空格、尖括号、残缺百分号与换行符的恶意查询串必须被安全编码，不能导致 URI.create 抛 500
        URI location = RedirectController.buildSafeLocation("https://example.com/p#sec", "q=a b<script>&bad=%2\r\nInject:1");
        assertEquals("https", location.getScheme());
        assertEquals("example.com", location.getHost());
        assertEquals("sec", location.getFragment());
        assertFalse(location.toString().contains("\r"));
        assertFalse(location.toString().contains("\n"));
    }
}
