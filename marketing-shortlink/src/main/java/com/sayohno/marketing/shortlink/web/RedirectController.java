package com.sayohno.marketing.shortlink.web;

import com.sayohno.marketing.shortlink.dao.entity.Link;
import com.sayohno.marketing.shortlink.service.QueryMerge;
import com.sayohno.marketing.shortlink.service.RedirectService;
import com.sayohno.marketing.common.config.MarketingProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.nio.charset.StandardCharsets;

@RestController
public class RedirectController {
    private final RedirectService redirectService;
    private final MarketingProperties properties;

    public RedirectController(RedirectService redirectService, MarketingProperties properties) {
        this.redirectService = redirectService;
        this.properties = properties;
    }

    @GetMapping("/s/{shortUri}")
    public ResponseEntity<Void> redirect(@PathVariable String shortUri, HttpServletRequest request, jakarta.servlet.http.HttpServletResponse httpResponse) {
        String visitor = com.sayohno.marketing.common.web.VisitorIdentity.resolve(request, httpResponse);
        Link link = redirectService.resolve(shortUri, visitor,
                com.sayohno.marketing.common.web.VisitorIdentity.humanCandidate(request),
                request.getParameter("c"));
        String destination = localActivityDestination(link.getOriginUrl(), properties.getShortlink().getPublicBaseUrl());
        String merged = QueryMerge.merge(destination, sanitizeQueryString(request.getQueryString()));
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(merged))
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
        return response.build();
    }

    /**
     * 对客户端传入的原始 queryString 做最小化百分号转义，防止恶意空格、花括号或控制字符触发 URI.create 500 异常。
     */
    static String sanitizeQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return null;
        }
        StringBuilder safe = new StringBuilder(rawQuery.length());
        for (int i = 0; i < rawQuery.length(); i++) {
            char ch = rawQuery.charAt(i);
            // 剔除控制字符，防止响应头注入风险
            if (ch <= 0x1F || ch == 0x7F) {
                continue;
            }
            if (isValidQueryChar(ch)) {
                safe.append(ch);
            } else {
                byte[] bytes = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
                for (byte b : bytes) {
                    safe.append('%');
                    safe.append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)));
                    safe.append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
                }
            }
        }
        return safe.isEmpty() ? null : safe.toString();
    }

    private static boolean isValidQueryChar(char ch) {
        return (ch >= 'a' && ch <= 'z')
                || (ch >= 'A' && ch <= 'Z')
                || (ch >= '0' && ch <= '9')
                || "-._~!$&'()*+,;=:@/?%".indexOf(ch) >= 0;
    }

    static String localActivityDestination(String origin, String publicBase) {
        URI target = URI.create(origin);
        URI configured = URI.create(publicBase);
        // Keep local activity redirects on the address used by the visitor's device.
        // External destinations and production-domain redirects retain their original URL.
        if (java.util.Set.of("127.0.0.1", "localhost", "::1", "[::1]").contains(configured.getHost())
                && java.util.Objects.equals(target.getScheme(), configured.getScheme())
                && java.util.Objects.equals(target.getAuthority(), configured.getAuthority())
                && target.getPath().matches("/a/\\d+")) {
            return target.getRawPath() + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
        }
        return origin;
    }

}
