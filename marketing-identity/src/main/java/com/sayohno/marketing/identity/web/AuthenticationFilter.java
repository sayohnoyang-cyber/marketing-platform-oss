package com.sayohno.marketing.identity.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.context.UserContext;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.common.result.RequestIds;
import com.sayohno.marketing.common.result.Result;
import com.sayohno.marketing.common.result.Results;
import com.sayohno.marketing.identity.service.IdentityContextLoader;
import com.sayohno.marketing.identity.session.IdentityRedisKeys;
import com.sayohno.marketing.identity.session.SessionStore;
import com.sayohno.marketing.identity.session.UserSession;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AuthenticationFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(AuthenticationFilter.class);
    /** X-Request-Id 严格校验正则：仅允许 1~64 位字母、数字、横杠与下划线，防止日志与响应头注入。 */
    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final int DEFAULT_LOGIN_LIMIT_PER_MINUTE = 60;
    private static final int DEFAULT_REGISTER_LIMIT_PER_MINUTE = 30;
    private static final long RATE_LIMIT_WINDOW_SECONDS = 60L;
    private static final int MAX_LOCAL_RATE_LIMIT_KEYS = 10_000;

    private final SessionStore sessionStore;
    private final IdentityContextLoader contextLoader;
    private final ObjectMapper objectMapper;
    private final MarketingProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final int loginLimitPerMinute;
    private final int registerLimitPerMinute;
    private final ConcurrentHashMap<String, LocalWindowCounter> localRateLimits = new ConcurrentHashMap<>();

    public AuthenticationFilter(SessionStore sessionStore,
                                IdentityContextLoader contextLoader,
                                ObjectMapper objectMapper,
                                MarketingProperties properties) {
        this(sessionStore, contextLoader, objectMapper, properties, null,
                DEFAULT_LOGIN_LIMIT_PER_MINUTE, DEFAULT_REGISTER_LIMIT_PER_MINUTE);
    }

    @Autowired
    public AuthenticationFilter(SessionStore sessionStore,
                                IdentityContextLoader contextLoader,
                                ObjectMapper objectMapper,
                                MarketingProperties properties,
                                ObjectProvider<StringRedisTemplate> redisProvider) {
        this(sessionStore, contextLoader, objectMapper, properties,
                redisProvider == null ? null : redisProvider.getIfAvailable(),
                DEFAULT_LOGIN_LIMIT_PER_MINUTE, DEFAULT_REGISTER_LIMIT_PER_MINUTE);
    }

    AuthenticationFilter(SessionStore sessionStore,
                         IdentityContextLoader contextLoader,
                         ObjectMapper objectMapper,
                         MarketingProperties properties,
                         StringRedisTemplate redisTemplate,
                         int loginLimitPerMinute,
                         int registerLimitPerMinute) {
        this.sessionStore = sessionStore;
        this.contextLoader = contextLoader;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.redisTemplate = redisTemplate;
        this.loginLimitPerMinute = Math.max(1, loginLimitPerMinute);
        this.registerLimitPerMinute = Math.max(1, registerLimitPerMinute);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = sanitizeRequestId(request.getHeader(RequestIds.HEADER));
        MDC.put(RequestIds.MDC_KEY, requestId);
        response.setHeader(RequestIds.HEADER, requestId);
        try {
            if (isPublic(request)) {
                // 对公开的登录与注册接口执行轻量频率限制，防止暴力破解与恶意批量注册
                if (!allowAuthEndpoint(request)) {
                    write(response, 429, ErrorCode.RATE_LIMITED);
                    return;
                }
                String path = request.getRequestURI();
                boolean activityEntry = "/api/public/activities/entry".equals(path)
                        || path.matches("/api/public/activities/\\d+/(visit|status)");
                String optionalToken = activityEntry ? readToken(request) : null;
                if (optionalToken != null) {
                    UserSession session = sessionStore.find(optionalToken).orElse(null);
                    Duration renewTtl = session == null ? null : effectiveTtl(session);
                    if (session != null && renewTtl == null) {
                        sessionStore.delete(optionalToken);
                    } else if (session != null) {
                        CurrentUser current = contextLoader.load(session);
                        if (current != null) {
                            sessionStore.touch(optionalToken, renewTtl);
                            UserContext.set(current);
                        }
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
            UserSession session = sessionStore.find(token).orElse(null);
            Duration renewTtl = session == null ? null : effectiveTtl(session);
            if (session != null && renewTtl == null) {
                sessionStore.delete(token);
                write(response, HttpServletResponse.SC_UNAUTHORIZED, ErrorCode.UNAUTHORIZED);
                return;
            }
            CurrentUser current = session == null ? null : contextLoader.load(session);
            if (current == null) {
                sessionStore.delete(token);
                write(response, HttpServletResponse.SC_UNAUTHORIZED, ErrorCode.UNAUTHORIZED);
                return;
            }
            if (isMerchantPath(request) && !current.hasMerchantAccess()) {
                write(response, HttpServletResponse.SC_FORBIDDEN, ErrorCode.FORBIDDEN);
                return;
            }
            sessionStore.touch(token, renewTtl);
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
        String path = request.getRequestURI();
        return "/api/health".equals(path)
                || "/api/identity/login".equals(path)
                || "/api/identity/register".equals(path)
                || "/error".equals(path)
                || ("GET".equalsIgnoreCase(request.getMethod()) && path.startsWith("/s/"))
                || ("GET".equalsIgnoreCase(request.getMethod()) && path.matches("/a/\\d+"))
                || "/api/public/activities/entry".equals(path)
                || ("POST".equalsIgnoreCase(request.getMethod()) && path.matches("/api/public/activities/\\d+/(visit|status)"));
    }

    private boolean isMerchantPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "/api/merchant".equals(path) || path.startsWith("/api/merchant/");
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

    private void write(HttpServletResponse response, int status, ErrorCode errorCode) throws IOException {
        Result<Void> body = Results.failure(errorCode);
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), body);
    }

    private String sanitizeRequestId(String raw) {
        if (raw == null || raw.isBlank()) {
            return UUID.randomUUID().toString().replace("-", "");
        }
        String trimmed = raw.trim();
        if (!REQUEST_ID_PATTERN.matcher(trimmed).matches()) {
            return UUID.randomUUID().toString().replace("-", "");
        }
        return trimmed;
    }

    private boolean allowAuthEndpoint(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI();
        String action;
        int limit;
        if ("/api/identity/login".equals(path)) {
            action = "login";
            limit = loginLimitPerMinute;
        } else if ("/api/identity/register".equals(path)) {
            action = "register";
            limit = registerLimitPerMinute;
        } else {
            return true;
        }
        String clientKey = normalizeClientKey(request.getRemoteAddr());
        long bucket = Instant.now().getEpochSecond() / RATE_LIMIT_WINDOW_SECONDS;
        if (redisTemplate != null && properties.getRedis().isEnabled()) {
            try {
                String redisKey = IdentityRedisKeys.authRateLimit(action, clientKey, bucket);
                Long count = redisTemplate.opsForValue().increment(redisKey);
                if (count != null && count == 1L) {
                    redisTemplate.expire(redisKey, Duration.ofSeconds(RATE_LIMIT_WINDOW_SECONDS + 5L));
                }
                return count == null || count <= limit;
            } catch (RuntimeException exception) {
                // Redis 临时不可用时降级到本地固定时间窗限流，保证认证防护与可用性
                log.warn("登录注册 Redis 限流失败，已降级单机限流 action={} client={}", action, clientKey, exception);
            }
        }
        return allowLocalRateLimit(action + ":" + clientKey, bucket, limit);
    }

    private boolean allowLocalRateLimit(String key, long bucket, int limit) {
        if (localRateLimits.size() > MAX_LOCAL_RATE_LIMIT_KEYS) {
            localRateLimits.entrySet().removeIf(entry -> entry.getValue().bucket < bucket);
            if (localRateLimits.size() > MAX_LOCAL_RATE_LIMIT_KEYS) {
                localRateLimits.clear();
            }
        }
        LocalWindowCounter counter = localRateLimits.compute(key, (k, existing) -> {
            if (existing == null || existing.bucket != bucket) {
                return new LocalWindowCounter(bucket);
            }
            return existing;
        });
        return counter.count.incrementAndGet() <= limit;
    }

    private String normalizeClientKey(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return "unknown";
        }
        return remoteAddr.trim().replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static final class LocalWindowCounter {
        private final long bucket;
        private final AtomicInteger count = new AtomicInteger(0);

        private LocalWindowCounter(long bucket) {
            this.bucket = bucket;
        }
    }
}
