package com.sayohno.marketing.identity.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.context.UserContext;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.common.result.RequestIds;
import com.sayohno.marketing.common.result.Result;
import com.sayohno.marketing.common.result.Results;
import com.sayohno.marketing.common.web.PublicEndpointPolicy;
import com.sayohno.marketing.identity.service.IdentityContextLoader;
import com.sayohno.marketing.identity.session.SessionStore;
import com.sayohno.marketing.identity.session.UserSession;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AuthenticationFilter extends OncePerRequestFilter {
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private final SessionStore sessionStore;
    private final IdentityContextLoader contextLoader;
    private final ObjectMapper objectMapper;
    private final MarketingProperties properties;
    private final List<PublicEndpointPolicy> publicPolicies;
    /** 本机会话续期节流表：避免 250ms 高频轮询重复发送 Redis EXPIRE。 */
    private final Cache<String, Long> lastTouched = Caffeine.newBuilder()
            .maximumSize(100_000)
            .expireAfterWrite(Duration.ofHours(1))
            .build();

    /**
     * 仅供未经过 Spring 容器装配的单元测试构造器使用；生产环境下由各模块通过 PublicEndpointPolicy SPI 自动注入。
     */
    public AuthenticationFilter(SessionStore sessionStore,
                                IdentityContextLoader contextLoader,
                                ObjectMapper objectMapper,
                                MarketingProperties properties) {
        this(sessionStore, contextLoader, objectMapper, properties, defaultTestPolicies());
    }

    @Autowired
    public AuthenticationFilter(SessionStore sessionStore,
                                IdentityContextLoader contextLoader,
                                ObjectMapper objectMapper,
                                MarketingProperties properties,
                                ObjectProvider<List<PublicEndpointPolicy>> policiesProvider) {
        this(sessionStore, contextLoader, objectMapper, properties,
                policiesProvider == null ? List.of() : policiesProvider.getIfAvailable(List::of));
    }

    public AuthenticationFilter(SessionStore sessionStore,
                                IdentityContextLoader contextLoader,
                                ObjectMapper objectMapper,
                                MarketingProperties properties,
                                List<PublicEndpointPolicy> publicPolicies) {
        this.sessionStore = sessionStore;
        this.contextLoader = contextLoader;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.publicPolicies = publicPolicies == null ? List.of() : List.copyOf(publicPolicies);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = resolveRequestId(request);
        MDC.put(RequestIds.MDC_KEY, requestId);
        response.setHeader(RequestIds.HEADER, requestId);
        try {
            if (isPublic(request)) {
                String optionalToken = supportsOptionalAuth(request) ? readToken(request) : null;
                if (optionalToken != null) {
                    AuthenticatedUser auth = authenticateToken(optionalToken, false);
                    if (auth != null) {
                        touchIfNeeded(optionalToken, auth.renewTtl());
                        UserContext.set(auth.user());
                    }
                }
                chain.doFilter(request, response);
                return;
            }
            String token = readToken(request);
            if (token == null) {
                write(response, HttpServletResponse.SC_UNAUTHORIZED, ErrorCode.UNAUTHORIZED);
                return;
            }
            boolean requireMerchantContext = requiresMerchantContext(request);
            AuthenticatedUser auth = authenticateToken(token, requireMerchantContext);
            if (auth == null) {
                write(response, HttpServletResponse.SC_UNAUTHORIZED, ErrorCode.UNAUTHORIZED);
                return;
            }
            CurrentUser current = auth.user();
            if (isMerchantPath(request) && !current.hasMerchantAccess()) {
                write(response, HttpServletResponse.SC_FORBIDDEN, ErrorCode.FORBIDDEN);
                return;
            }
            touchIfNeeded(token, auth.renewTtl());
            request.setAttribute(AuthAttributes.TOKEN, token);
            UserContext.set(current);
            try {
                chain.doFilter(request, response);
            } finally {
                UserContext.clear();
            }
        } finally {
            UserContext.clear();
            MDC.remove(RequestIds.MDC_KEY);
        }
    }

    private boolean isPublic(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        return publicPolicies.stream().anyMatch(policy -> policy.isPublic(request));
    }

    private boolean supportsOptionalAuth(HttpServletRequest request) {
        return publicPolicies.stream().anyMatch(policy -> policy.supportsOptionalAuth(request));
    }

    private static List<PublicEndpointPolicy> defaultTestPolicies() {
        return List.of(
                new IdentityPublicEndpointPolicy(),
                new PublicEndpointPolicy() {
                    @Override
                    public boolean isPublic(HttpServletRequest request) {
                        String path = request.getRequestURI();
                        String method = request.getMethod();
                        return "/api/health".equals(path)
                                || "/error".equals(path)
                                || ("GET".equalsIgnoreCase(method) && (path.startsWith("/s/") || path.matches("/a/\\d+")))
                                || "/api/public/activities/entry".equals(path)
                                || ("POST".equalsIgnoreCase(method) && path.matches("/api/public/activities/\\d+/(visit|status)"));
                    }

                    @Override
                    public boolean supportsOptionalAuth(HttpServletRequest request) {
                        String path = request.getRequestURI();
                        return "/api/public/activities/entry".equals(path)
                                || path.matches("/api/public/activities/\\d+/(visit|status)");
                    }
                }
        );
    }

    private boolean isMerchantPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "/api/merchant".equals(path) || path.startsWith("/api/merchant/");
    }

    /**
     * C 端用户热路径（/api/user/**）与公开可选鉴权路径不依赖商家工作空间与门店，跳过相关查库与上下文装配。
     */
    private boolean requiresMerchantContext(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return true;
        }
        return !"/api/user".equals(path) && !path.startsWith("/api/user/");
    }

    private String readToken(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authorization.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        String token = request.getHeader("Token");
        if (token == null || token.isBlank()) {
            return null;
        }
        return token.trim();
    }

    private Duration effectiveTtl(UserSession session) {
        Duration ttl = properties.getSession().getTtl();
        Duration maxLifetime = properties.getSession().getMaxLifetime();
        if (session.getLoginAtEpochSeconds() <= 0 || maxLifetime == null || maxLifetime.isZero() || maxLifetime.isNegative()) {
            return ttl;
        }
        long elapsedSeconds = Math.max(0L, Instant.now().getEpochSecond() - session.getLoginAtEpochSeconds());
        Duration remaining = maxLifetime.minusSeconds(elapsedSeconds);
        if (remaining.isZero() || remaining.isNegative()) {
            return null;
        }
        return remaining.compareTo(ttl) < 0 ? remaining : ttl;
    }

    /**
     * 对客户端透传的 X-Request-Id 做白名单校验，防止日志伪造、响应头注入或超长 payload 穿透。
     */
    private static String resolveRequestId(HttpServletRequest request) {
        String requestId = request.getHeader(RequestIds.HEADER);
        if (requestId != null && SAFE_REQUEST_ID.matcher(requestId).matches()) {
            return requestId;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 合并会话存在性、最长有效期、版本号与账号启用态校验，避免重复查表，失效时主动清理令牌。
     */
    private AuthenticatedUser authenticateToken(String token, boolean requireMerchantContext) {
        UserSession session = sessionStore.find(token).orElse(null);
        if (session == null) {
            lastTouched.invalidate(token);
            return null;
        }
        Duration renewTtl = effectiveTtl(session);
        if (renewTtl == null) {
            invalidateSession(token);
            return null;
        }
        IdentityContextLoader.AuthOutcome outcome = contextLoader.authenticate(session, requireMerchantContext);
        if (outcome != null) {
            if (outcome.status() != IdentityContextLoader.AuthStatus.OK || outcome.user() == null) {
                invalidateSession(token);
                return null;
            }
            return new AuthenticatedUser(outcome.user(), renewTtl);
        }
        // 兼容仅 stub 旧方法（isRevoked/load）的单元测试 Mock 对象
        if (contextLoader.isRevoked(session)) {
            invalidateSession(token);
            return null;
        }
        CurrentUser current = contextLoader.load(session);
        if (current == null) {
            invalidateSession(token);
            return null;
        }
        return new AuthenticatedUser(current, renewTtl);
    }

    private void invalidateSession(String token) {
        sessionStore.delete(token);
        lastTouched.invalidate(token);
    }

    /**
     * 会话续期节流：同一令牌在 touchInterval 窗口内仅向 Redis 发送一次 EXPIRE，
     * 临近 maxLifetime 硬上限时精确放行避免过期漂移。
     */
    private void touchIfNeeded(String token, Duration renewTtl) {
        Duration configured = properties.getSession().getTouchInterval();
        if (configured == null || configured.isZero() || configured.isNegative()) {
            sessionStore.touch(token, renewTtl);
            return;
        }
        Duration ttl = properties.getSession().getTtl();
        Duration effectiveInterval = configured;
        if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
            Duration maxInterval = Duration.ofSeconds(Math.max(1L, ttl.getSeconds() / 4L));
            if (effectiveInterval.compareTo(maxInterval) > 0) {
                effectiveInterval = maxInterval;
            }
        }
        if (renewTtl.compareTo(effectiveInterval.multipliedBy(2)) <= 0) {
            sessionStore.touch(token, renewTtl);
            lastTouched.put(token, Instant.now().getEpochSecond());
            return;
        }
        long nowSec = Instant.now().getEpochSecond();
        Long previous = lastTouched.getIfPresent(token);
        if (previous == null || nowSec - previous >= effectiveInterval.getSeconds()) {
            sessionStore.touch(token, renewTtl);
            lastTouched.put(token, nowSec);
        }
    }

    private record AuthenticatedUser(CurrentUser user, Duration renewTtl) {
    }

    private void write(HttpServletResponse response, int status, ErrorCode errorCode) throws IOException {
        Result<Void> body = Results.failure(errorCode);
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), body);
    }
}
