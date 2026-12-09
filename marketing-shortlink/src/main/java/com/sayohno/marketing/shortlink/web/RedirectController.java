package com.sayohno.marketing.shortlink.web;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.shortlink.dao.entity.Link;
import com.sayohno.marketing.shortlink.service.PublicLinkAddress;
import com.sayohno.marketing.shortlink.service.QueryMerge;
import com.sayohno.marketing.shortlink.service.RedirectService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
public class RedirectController {
    private static final Logger log = LoggerFactory.getLogger(RedirectController.class);
    private final RedirectService redirectService;
    private final MarketingProperties properties;

    public RedirectController(RedirectService redirectService, MarketingProperties properties) {
        this.redirectService = redirectService;
        this.properties = properties;
    }

    @GetMapping("/s/{shortUri}")
    public ResponseEntity<Void> redirect(@PathVariable String shortUri,
                                         HttpServletRequest request,
                                         HttpServletResponse httpResponse) {
        String visitor = com.sayohno.marketing.common.web.VisitorIdentity.resolve(request, httpResponse);
        String forwardedHost = request.getHeader("X-Forwarded-Host");
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        Link link = redirectService.resolve(
                shortUri,
                visitor,
                com.sayohno.marketing.common.web.VisitorIdentity.humanCandidate(request),
                forwardedHost,
                forwardedProto);
        String effectiveBase = PublicLinkAddress.base(
                properties.getShortlink().getPublicBaseUrl(),
                properties.getShortlink().isTrustForwarded(),
                forwardedHost,
                forwardedProto);
        String destination = localActivityDestination(link.getOriginUrl(), effectiveBase);
        URI location = buildSafeLocation(destination, request.getQueryString());
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(location)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    static URI buildSafeLocation(String destination, String rawQuery) {
        String merged = QueryMerge.merge(destination, rawQuery);
        try {
            return URI.create(merged);
        } catch (IllegalArgumentException exception) {
            // 极端异常情况下丢弃外部非法 query，保障正常 302 跳转而不报 500
            log.warn("重定向合并 query 后 URI 仍不合法，已回退到原始落地页 destination={}", destination, exception);
            return URI.create(destination);
        }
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
            String pathAndQuery = target.getRawPath() + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            return target.getRawFragment() == null ? pathAndQuery : pathAndQuery + "#" + target.getRawFragment();
        }
        return origin;
    }
}
