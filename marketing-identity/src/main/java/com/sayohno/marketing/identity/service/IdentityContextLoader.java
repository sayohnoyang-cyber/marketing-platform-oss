package com.sayohno.marketing.identity.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.context.UserRole;
import com.sayohno.marketing.identity.IamStatus;
import com.sayohno.marketing.identity.dao.entity.IamMerchant;
import com.sayohno.marketing.identity.dao.entity.IamMerchantMember;
import com.sayohno.marketing.identity.dao.entity.IamShop;
import com.sayohno.marketing.identity.dao.entity.IamUser;
import com.sayohno.marketing.identity.dao.mapper.IamMerchantMapper;
import com.sayohno.marketing.identity.dao.mapper.IamMerchantMemberMapper;
import com.sayohno.marketing.identity.dao.mapper.IamShopMapper;
import com.sayohno.marketing.identity.dao.mapper.IamUserMapper;
import com.sayohno.marketing.identity.session.IdentityRedisKeys;
import com.sayohno.marketing.identity.session.UserSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 用户身份与工作空间权限上下文加载器：
 * 1. 合并会话版本校验与账号状态加载为单次查询，彻底消除单请求连查 iam_user 两次；
 * 2. 生产启用 Redis + Pub/Sub 且配置 authStateCacheTtl > 0 时，用户安全态与工作空间态走 L1(Caffeine) + L2(Redis 5m) + Pub/Sub 毫秒级广播失效，热路径 0 MySQL 查询；
 * 3. C 端热路径（requireMerchantContext=false）直接跳过工作空间、成员与门店查询；
 * 4. 无 Redis 或 authStateCacheTtl=0 时严格实时查库，保持存量测试契约不变。
 */
@Service
public class IdentityContextLoader {
    public static final String INVALIDATION_CHANNEL = "identity:cache:evict";
    private static final Duration L2_STATE_TTL = Duration.ofMinutes(5);

    private final IamUserMapper userMapper;
    private final IamMerchantMemberMapper memberMapper;
    private final IamShopMapper shopMapper;
    private final IamMerchantMapper merchantMapper;
    private final MarketingProperties properties;
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final ObjectMapper objectMapper;
    private final Cache<String, CurrentUser> cache;
    private final Cache<Long, UserAuthState> userStateCache;
    private final Cache<Long, MerchantState> merchantStateCache;
    private volatile boolean pubSubActive;

    public IdentityContextLoader(IamUserMapper userMapper,
                                 IamMerchantMemberMapper memberMapper,
                                 IamShopMapper shopMapper,
                                 IamMerchantMapper merchantMapper,
                                 MarketingProperties properties) {
        this(userMapper, memberMapper, shopMapper, merchantMapper, properties, null, new ObjectMapper());
    }

    public IdentityContextLoader(IamUserMapper userMapper,
                                 IamMerchantMemberMapper memberMapper,
                                 IamShopMapper shopMapper,
                                 IamMerchantMapper merchantMapper,
                                 MarketingProperties properties,
                                 ObjectProvider<StringRedisTemplate> redisProvider) {
        this(userMapper, memberMapper, shopMapper, merchantMapper, properties, redisProvider, new ObjectMapper());
    }

    @Autowired
    public IdentityContextLoader(IamUserMapper userMapper,
                                 IamMerchantMemberMapper memberMapper,
                                 IamShopMapper shopMapper,
                                 IamMerchantMapper merchantMapper,
                                 MarketingProperties properties,
                                 ObjectProvider<StringRedisTemplate> redisProvider,
                                 ObjectMapper objectMapper) {
        this.userMapper = userMapper;
        this.memberMapper = memberMapper;
        this.shopMapper = shopMapper;
        this.merchantMapper = merchantMapper;
        this.properties = properties;
        this.redisProvider = redisProvider;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.cache = Caffeine.newBuilder()
                .maximumSize(50_000)
                .expireAfter(new Expiry<String, CurrentUser>() {
                    @Override
                    public long expireAfterCreate(String key, CurrentUser value, long currentTime) {
                        return effectiveContextCacheTtlNanos();
                    }

                    @Override
                    public long expireAfterUpdate(String key, CurrentUser value, long currentTime, long currentDuration) {
                        return effectiveContextCacheTtlNanos();
                    }

                    @Override
                    public long expireAfterRead(String key, CurrentUser value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
        this.userStateCache = Caffeine.newBuilder()
                .maximumSize(100_000)
                .expireAfter(new Expiry<Long, UserAuthState>() {
                    @Override
                    public long expireAfterCreate(Long key, UserAuthState value, long currentTime) {
                        return authStateCacheTtlNanos();
                    }

                    @Override
                    public long expireAfterUpdate(Long key, UserAuthState value, long currentTime, long currentDuration) {
                        return authStateCacheTtlNanos();
                    }

                    @Override
                    public long expireAfterRead(Long key, UserAuthState value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
        this.merchantStateCache = Caffeine.newBuilder()
                .maximumSize(20_000)
                .expireAfter(new Expiry<Long, MerchantState>() {
                    @Override
                    public long expireAfterCreate(Long key, MerchantState value, long currentTime) {
                        return authStateCacheTtlNanos();
                    }

                    @Override
                    public long expireAfterUpdate(Long key, MerchantState value, long currentTime, long currentDuration) {
                        return authStateCacheTtlNanos();
                    }

                    @Override
                    public long expireAfterRead(Long key, MerchantState value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    /**
     * 标记 Redis Pub/Sub 失效订阅容器已就绪，允许启用安全态 L1/L2 缓存。
     */
    public void markPubSubActive(boolean active) {
        this.pubSubActive = active;
        if (!active) {
            evictAllLocally();
        }
    }

    /**
     * 单次合并完成账号启用态、会话版本号校验与权限上下文加载，消除单请求连查 iam_user 两次。
     */
    public AuthOutcome authenticate(UserSession session, boolean requireMerchantContext) {
        if (session == null || session.getUserId() == null) {
            return new AuthOutcome(AuthStatus.DISABLED, null);
        }
        UserAuthState state = loadUserAuthState(session.getUserId());
        if (state == null || state.status() != IamStatus.ENABLED) {
            evictUserLocally(session.getUserId());
            return new AuthOutcome(AuthStatus.DISABLED, null);
        }
        if (session.getSessionVersion() != state.sessionVersion()) {
            return new AuthOutcome(AuthStatus.REVOKED, null);
        }
        // C 端秒杀与公开可选鉴权路径不依赖商家工作空间与店铺，直接构造轻量身份，跳过所有工作空间/成员查询。
        if (!requireMerchantContext || session.getMerchantId() == null) {
            CurrentUser basic = CurrentUser.builder()
                    .userId(state.userId())
                    .username(state.username())
                    .roles(Set.of(UserRole.USER))
                    .build();
            return new AuthOutcome(AuthStatus.OK, basic);
        }
        CurrentUser full = loadWithMerchantContext(state, session);
        return new AuthOutcome(AuthStatus.OK, full);
    }

    public boolean isRevoked(UserSession session) {
        if (session == null || session.getUserId() == null) {
            return true;
        }
        if (isAuthStateCacheEnabled()) {
            UserAuthState state = loadUserAuthState(session.getUserId());
            return state == null || session.getSessionVersion() != state.sessionVersion();
        }
        Long version = userMapper.sessionVersion(session.getUserId());
        return version == null || session.getSessionVersion() != version;
    }

    public CurrentUser load(UserSession session) {
        if (session == null || session.getUserId() == null) {
            return null;
        }
        UserAuthState state = loadUserAuthState(session.getUserId());
        if (state == null || state.status() != IamStatus.ENABLED) {
            evictUserLocally(session.getUserId());
            return null;
        }
        return loadWithMerchantContext(state, session);
    }

    /**
     * 失效指定用户的本地与 Redis 共享状态缓存，并通过 Redis Pub/Sub 广播通知集群内其他节点同步清除。
     */
    public void evictUser(long userId) {
        evictUserLocally(userId);
        deleteRedisKey(IdentityRedisKeys.userState(userId));
        publishInvalidation("u:" + userId);
    }

    /**
     * 失效指定工作空间的本地与 Redis 共享状态缓存，并广播清除所有节点相关角色上下文。
     */
    public void evictMerchant(long merchantId) {
        evictMerchantLocally(merchantId);
        deleteRedisKey(IdentityRedisKeys.merchantState(merchantId));
        publishInvalidation("m:" + merchantId);
    }

    /**
     * 清空本机全部身份 L1 缓存（用于 Pub/Sub 断线重连后兜底消除漏广播窗口）。
     */
    public void evictAllLocally() {
        userStateCache.invalidateAll();
        merchantStateCache.invalidateAll();
        cache.invalidateAll();
    }

    /**
     * 处理来自 Redis Pub/Sub 的集群缓存失效通知。
     */
    public void handleInvalidation(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        String trimmed = message.trim();
        if ("all".equals(trimmed)) {
            evictAllLocally();
            return;
        }
        if (trimmed.startsWith("u:")) {
            try {
                evictUserLocally(Long.parseLong(trimmed.substring(2)));
            } catch (NumberFormatException ignored) {
            }
            return;
        }
        if (trimmed.startsWith("m:")) {
            try {
                evictMerchantLocally(Long.parseLong(trimmed.substring(2)));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    private CurrentUser loadWithMerchantContext(UserAuthState user, UserSession session) {
        MerchantState workspace = session.getMerchantId() == null ? null : loadMerchantState(session.getMerchantId());
        if (workspace != null && workspace.status() != IamStatus.ENABLED) {
            workspace = null;
        }
        Long activeMerchantId = workspace == null ? null : workspace.merchantId();
        long ttlNanos = effectiveContextCacheTtlNanos();
        String cacheKey = user.userId() + ":" + activeMerchantId + ":" + session.getStoreCode();
        if (ttlNanos > 0) {
            CurrentUser cached = cache.getIfPresent(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        CurrentUser loaded = loadFromDatabase(user, session, workspace);
        if (ttlNanos > 0 && loaded != null) {
            cache.put(cacheKey, loaded);
        }
        return loaded;
    }

    private UserAuthState loadUserAuthState(long userId) {
        boolean cacheEnabled = isAuthStateCacheEnabled();
        if (cacheEnabled) {
            UserAuthState local = userStateCache.getIfPresent(userId);
            if (local != null) {
                return local;
            }
            UserAuthState fromRedis = readRedisState(IdentityRedisKeys.userState(userId), UserAuthState.class);
            if (fromRedis != null) {
                userStateCache.put(userId, fromRedis);
                return fromRedis;
            }
        }
        IamUser user = userMapper.selectById(userId);
        if (user == null) {
            return null;
        }
        UserAuthState loaded = new UserAuthState(
                user.getId(),
                user.getUsername(),
                user.getStatus() == null ? 0 : user.getStatus(),
                user.getSessionVersion() == null ? 0L : user.getSessionVersion()
        );
        if (cacheEnabled) {
            writeRedisState(IdentityRedisKeys.userState(userId), loaded);
            userStateCache.put(userId, loaded);
        }
        return loaded;
    }

    private MerchantState loadMerchantState(long merchantId) {
        boolean cacheEnabled = isAuthStateCacheEnabled();
        if (cacheEnabled) {
            MerchantState local = merchantStateCache.getIfPresent(merchantId);
            if (local != null) {
                return local;
            }
            MerchantState fromRedis = readRedisState(IdentityRedisKeys.merchantState(merchantId), MerchantState.class);
            if (fromRedis != null) {
                merchantStateCache.put(merchantId, fromRedis);
                return fromRedis;
            }
        }
        IamMerchant workspace = merchantMapper.selectById(merchantId);
        if (workspace == null) {
            return null;
        }
        MerchantState loaded = new MerchantState(
                workspace.getId(),
                workspace.getStatus() == null ? 0 : workspace.getStatus(),
                workspace.getOwnerUserId()
        );
        if (cacheEnabled) {
            writeRedisState(IdentityRedisKeys.merchantState(merchantId), loaded);
            merchantStateCache.put(merchantId, loaded);
        }
        return loaded;
    }

    private boolean isAuthStateCacheEnabled() {
        return pubSubActive
                && authStateCacheTtlNanos() > 0
                && redisProvider != null
                && redisProvider.getIfAvailable() != null;
    }

    private long authStateCacheTtlNanos() {
        Duration ttl = properties.getSession().getAuthStateCacheTtl();
        return ttl == null ? 0L : Math.max(0L, ttl.toNanos());
    }

    private long effectiveContextCacheTtlNanos() {
        Duration ctxTtl = properties.getSession().getContextCacheTtl();
        long ctxNanos = ctxTtl == null ? 0L : Math.max(0L, ctxTtl.toNanos());
        if (isAuthStateCacheEnabled()) {
            return Math.max(ctxNanos, authStateCacheTtlNanos());
        }
        return ctxNanos;
    }

    private <T> T readRedisState(String key, Class<T> type) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return null;
        }
        try {
            String raw = redis.opsForValue().get(key);
            if (raw != null && !raw.isBlank()) {
                return objectMapper.readValue(raw, type);
            }
        } catch (Exception ignored) {
            deleteRedisKey(key);
        }
        return null;
    }

    private void writeRedisState(String key, Object value) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(value), L2_STATE_TTL);
        } catch (Exception ignored) {
        }
    }

    private void deleteRedisKey(String key) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            redis.delete(key);
        } catch (RuntimeException ignored) {
        }
    }

    private void evictUserLocally(long userId) {
        userStateCache.invalidate(userId);
        String prefix = userId + ":";
        cache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    }

    private void evictMerchantLocally(long merchantId) {
        merchantStateCache.invalidate(merchantId);
        String marker = ":" + merchantId + ":";
        cache.asMap().keySet().removeIf(key -> key.contains(marker));
    }

    private void publishInvalidation(String payload) {
        StringRedisTemplate redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        if (redis == null) {
            return;
        }
        try {
            redis.convertAndSend(INVALIDATION_CHANNEL, payload);
        } catch (RuntimeException ignored) {
            // 广播失败时仍依赖短 TTL 兜底，不影响主业务流程。
        }
    }

    private CurrentUser loadFromDatabase(UserAuthState user, UserSession session, MerchantState workspace) {
        Set<String> roles = new LinkedHashSet<>();
        roles.add(UserRole.USER);
        Long merchantId = null;
        if (workspace != null) {
            if (Long.valueOf(user.userId()).equals(workspace.ownerUserId())) {
                merchantId = workspace.merchantId();
                roles.add(UserRole.OWNER);
            }
            IamMerchantMember member = memberMapper.selectOne(Wrappers.<IamMerchantMember>lambdaQuery()
                    .eq(IamMerchantMember::getMerchantId, session.getMerchantId())
                    .eq(IamMerchantMember::getUserId, user.userId())
                    .eq(IamMerchantMember::getStatus, IamStatus.ENABLED));
            if (member != null && UserRole.merchantRole(member.getRole())) {
                merchantId = member.getMerchantId();
                roles.add(member.getRole());
            }
        }
        String storeCode = null;
        if (merchantId != null && session.getStoreCode() != null) {
            IamShop shop = shopMapper.selectOne(Wrappers.<IamShop>lambdaQuery()
                    .eq(IamShop::getMerchantId, merchantId)
                    .eq(IamShop::getStoreCode, session.getStoreCode())
                    .eq(IamShop::getStatus, IamStatus.ENABLED));
            if (shop != null) {
                storeCode = shop.getStoreCode();
            }
        }
        return CurrentUser.builder()
                .userId(user.userId())
                .username(user.username())
                .merchantId(merchantId)
                .storeCode(storeCode)
                .roles(roles)
                .build();
    }

    public enum AuthStatus {
        OK,
        REVOKED,
        DISABLED
    }

    public record AuthOutcome(AuthStatus status, CurrentUser user) {
    }

    private record UserAuthState(long userId, String username, int status, long sessionVersion) {
    }

    private record MerchantState(long merchantId, int status, Long ownerUserId) {
    }
}
