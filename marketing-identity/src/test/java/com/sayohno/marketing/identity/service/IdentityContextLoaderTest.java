package com.sayohno.marketing.identity.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.identity.IamStatus;
import com.sayohno.marketing.identity.dao.entity.IamUser;
import com.sayohno.marketing.identity.dao.mapper.IamMerchantMapper;
import com.sayohno.marketing.identity.dao.mapper.IamMerchantMemberMapper;
import com.sayohno.marketing.identity.dao.mapper.IamShopMapper;
import com.sayohno.marketing.identity.dao.mapper.IamUserMapper;
import com.sayohno.marketing.identity.session.UserSession;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdentityContextLoaderTest {

    @Test
    @SuppressWarnings("unchecked")
    void cachesUserAuthStateWithPubSubAndInvalidatesAcrossNodes() {
        IamUserMapper userMapper = mock(IamUserMapper.class);
        IamMerchantMemberMapper memberMapper = mock(IamMerchantMemberMapper.class);
        IamShopMapper shopMapper = mock(IamShopMapper.class);
        IamMerchantMapper merchantMapper = mock(IamMerchantMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redis);

        IamUser dbUser = new IamUser();
        dbUser.setId(7L);
        dbUser.setUsername("seckill-user");
        dbUser.setStatus(IamStatus.ENABLED);
        dbUser.setSessionVersion(1L);
        when(userMapper.selectById(7L)).thenReturn(dbUser);

        MarketingProperties properties = new MarketingProperties();
        properties.getSession().setAuthStateCacheTtl(Duration.ofSeconds(15));
        IdentityContextLoader loader = new IdentityContextLoader(
                userMapper, memberMapper, shopMapper, merchantMapper, properties, redisProvider, new ObjectMapper());
        loader.markPubSubActive(true);

        UserSession session = new UserSession();
        session.setUserId(7L);
        session.setMerchantId(99L);
        session.setSessionVersion(1L);

        // C 端路径连续鉴权 3 次：仅首次查 1 次 iam_user，后续全部命中 L1，且 0 次查 merchant/member/shop
        for (int i = 0; i < 3; i++) {
            IdentityContextLoader.AuthOutcome outcome = loader.authenticate(session, false);
            assertEquals(IdentityContextLoader.AuthStatus.OK, outcome.status());
            assertEquals("seckill-user", outcome.user().getUsername());
            assertNull(outcome.user().getMerchantId());
        }
        verify(userMapper, times(1)).selectById(7L);
        verify(merchantMapper, never()).selectById(any());
        verify(memberMapper, never()).selectOne(any());
        verify(shopMapper, never()).selectOne(any());

        // 模拟改密递增版本后收到跨节点 Pub/Sub 失效广播
        dbUser.setSessionVersion(2L);
        loader.handleInvalidation("u:7");
        IdentityContextLoader.AuthOutcome revoked = loader.authenticate(session, false);
        assertEquals(IdentityContextLoader.AuthStatus.REVOKED, revoked.status());
        verify(userMapper, times(2)).selectById(7L);

        // 主动 evictUser 应删除 Redis 共享键并广播
        loader.evictUser(7L);
        verify(redis).delete("identity:user:state:7");
        verify(redis).convertAndSend(eq(IdentityContextLoader.INVALIDATION_CHANNEL), eq("u:7"));
    }

    @Test
    void bypassesStateCacheWhenPubSubInactiveOrTtlZero() {
        IamUserMapper userMapper = mock(IamUserMapper.class);
        IamMerchantMemberMapper memberMapper = mock(IamMerchantMemberMapper.class);
        IamShopMapper shopMapper = mock(IamShopMapper.class);
        IamMerchantMapper merchantMapper = mock(IamMerchantMapper.class);

        IamUser dbUser = new IamUser();
        dbUser.setId(8L);
        dbUser.setUsername("direct-user");
        dbUser.setStatus(IamStatus.ENABLED);
        dbUser.setSessionVersion(0L);
        when(userMapper.selectById(8L)).thenReturn(dbUser);

        MarketingProperties properties = new MarketingProperties();
        properties.getSession().setAuthStateCacheTtl(Duration.ZERO);
        IdentityContextLoader loader = new IdentityContextLoader(
                userMapper, memberMapper, shopMapper, merchantMapper, properties);

        UserSession session = new UserSession();
        session.setUserId(8L);
        session.setSessionVersion(0L);
        assertEquals(IdentityContextLoader.AuthStatus.OK, loader.authenticate(session, false).status());
        dbUser.setStatus(IamStatus.DISABLED);
        assertEquals(IdentityContextLoader.AuthStatus.DISABLED, loader.authenticate(session, false).status());
        verify(userMapper, times(2)).selectById(8L);
    }
}
