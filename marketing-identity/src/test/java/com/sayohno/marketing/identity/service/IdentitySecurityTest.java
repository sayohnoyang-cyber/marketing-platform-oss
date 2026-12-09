package com.sayohno.marketing.identity.service;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.context.UserContext;
import com.sayohno.marketing.common.context.UserRole;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.identity.IamStatus;
import com.sayohno.marketing.identity.dao.entity.IamMerchant;
import com.sayohno.marketing.identity.dao.entity.IamMerchantMember;
import com.sayohno.marketing.identity.dao.entity.IamShop;
import com.sayohno.marketing.identity.dao.entity.IamUser;
import com.sayohno.marketing.identity.dao.mapper.IamMerchantMapper;
import com.sayohno.marketing.identity.dao.mapper.IamMerchantMemberMapper;
import com.sayohno.marketing.identity.dao.mapper.IamShopMapper;
import com.sayohno.marketing.identity.dao.mapper.IamUserMapper;
import com.sayohno.marketing.identity.session.SessionStore;
import com.sayohno.marketing.identity.session.UserSession;
import com.sayohno.marketing.identity.web.dto.LoginRequest;
import com.sayohno.marketing.identity.web.dto.LoginResponse;
import com.sayohno.marketing.identity.web.dto.MemberView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdentitySecurityTest {

    @AfterEach
    void cleanup() {
        UserContext.clear();
    }

    @Test
    void contextLoaderBlocksDisabledMerchantEvenForActiveMember() {
        IamUserMapper userMapper = mock(IamUserMapper.class);
        IamMerchantMemberMapper memberMapper = mock(IamMerchantMemberMapper.class);
        IamShopMapper shopMapper = mock(IamShopMapper.class);
        IamMerchantMapper merchantMapper = mock(IamMerchantMapper.class);

        IamUser user = new IamUser();
        user.setId(10L);
        user.setUsername("operator-1");
        user.setStatus(IamStatus.ENABLED);
        when(userMapper.selectById(10L)).thenReturn(user);

        IamMerchant disabledMerchant = new IamMerchant();
        disabledMerchant.setId(100L);
        disabledMerchant.setName("已停用商家");
        disabledMerchant.setStatus(IamStatus.DISABLED);
        when(merchantMapper.selectById(100L)).thenReturn(disabledMerchant);

        IamMerchantMember member = new IamMerchantMember();
        member.setMerchantId(100L);
        member.setUserId(10L);
        member.setRole(UserRole.OPERATOR);
        member.setStatus(IamStatus.ENABLED);
        when(memberMapper.selectOne(any())).thenReturn(member);

        IdentityContextLoader loader = new IdentityContextLoader(
                userMapper, memberMapper, shopMapper, merchantMapper, new MarketingProperties());
        UserSession session = new UserSession();
        session.setUserId(10L);
        session.setMerchantId(100L);
        session.setStoreCode("S001");

        CurrentUser loaded = loader.load(session);
        assertNull(loaded.getMerchantId());
        assertNull(loaded.getStoreCode());
        assertFalse(loaded.hasMerchantAccess());
        assertEquals(Set.of(UserRole.USER), loaded.getRoles());
        verify(memberMapper, never()).selectOne(any());
    }

    @Test
    void loginSkipsDisabledMerchantAndSwitchMerchantRejectsDisabledMerchant() {
        IamUserMapper userMapper = mock(IamUserMapper.class);
        IamMerchantMapper merchantMapper = mock(IamMerchantMapper.class);
        IamMerchantMemberMapper memberMapper = mock(IamMerchantMemberMapper.class);
        IamShopMapper shopMapper = mock(IamShopMapper.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        SessionStore sessionStore = mock(SessionStore.class);
        IdentityContextLoader contextLoader = new IdentityContextLoader(
                userMapper, memberMapper, shopMapper, merchantMapper, new MarketingProperties());
        MerchantAccessService accessService = new MerchantAccessService(shopMapper);
        AuthService authService = new AuthService(
                userMapper, merchantMapper, memberMapper, shopMapper,
                passwordEncoder, sessionStore, contextLoader, accessService, new MarketingProperties());

        IamUser user = new IamUser();
        user.setId(11L);
        user.setUsername("member-user");
        user.setPasswordHash("hashed");
        user.setStatus(IamStatus.ENABLED);
        when(userMapper.selectOne(any())).thenReturn(user);
        when(userMapper.selectById(11L)).thenReturn(user);
        when(passwordEncoder.matches("secret", "hashed")).thenReturn(true);

        IamMerchantMember disabledMem = new IamMerchantMember();
        disabledMem.setMerchantId(201L);
        disabledMem.setUserId(11L);
        disabledMem.setRole(UserRole.OPERATOR);
        disabledMem.setStatus(IamStatus.ENABLED);

        IamMerchantMember enabledMem = new IamMerchantMember();
        enabledMem.setMerchantId(202L);
        enabledMem.setUserId(11L);
        enabledMem.setRole(UserRole.OPERATOR);
        enabledMem.setStatus(IamStatus.ENABLED);
        when(memberMapper.selectList(any())).thenReturn(List.of(disabledMem, enabledMem));
        when(memberMapper.selectOne(any())).thenReturn(enabledMem);

        IamMerchant disabledMerchant = new IamMerchant();
        disabledMerchant.setId(201L);
        disabledMerchant.setName("停用商家");
        disabledMerchant.setStatus(IamStatus.DISABLED);

        IamMerchant enabledMerchant = new IamMerchant();
        enabledMerchant.setId(202L);
        enabledMerchant.setName("正常商家");
        enabledMerchant.setStatus(IamStatus.ENABLED);

        when(merchantMapper.selectOne(any())).thenReturn(null);
        when(merchantMapper.selectBatchIds(any())).thenReturn(List.of(disabledMerchant, enabledMerchant));
        when(merchantMapper.selectById(201L)).thenReturn(disabledMerchant);
        when(merchantMapper.selectById(202L)).thenReturn(enabledMerchant);

        LoginRequest request = new LoginRequest();
        request.setUsername("member-user");
        request.setPassword("secret");
        LoginResponse response = authService.login(request);
        assertEquals("202", response.getMerchantId());
        assertEquals(1, response.getMemberships().size());
        assertEquals("202", response.getMemberships().get(0).getMerchantId());

        // 切换到已停用商家必须被拒绝
        UserContext.set(CurrentUser.builder().userId(11L).username("member-user").merchantId(202L)
                .roles(Set.of(UserRole.USER, UserRole.OPERATOR)).build());
        BizException ex = assertThrows(BizException.class, () -> authService.switchMerchant("tok-1", 201L));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
    }

    @Test
    void switchContextPreservesOriginalLoginTimeAndListMembersUsesBatchQuery() {
        IamUserMapper userMapper = mock(IamUserMapper.class);
        IamMerchantMapper merchantMapper = mock(IamMerchantMapper.class);
        IamMerchantMemberMapper memberMapper = mock(IamMerchantMemberMapper.class);
        IamShopMapper shopMapper = mock(IamShopMapper.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        SessionStore sessionStore = mock(SessionStore.class);
        IdentityContextLoader contextLoader = mock(IdentityContextLoader.class);
        MerchantAccessService accessService = new MerchantAccessService(shopMapper);
        MarketingProperties properties = new MarketingProperties();
        properties.getSession().setTtl(Duration.ofMinutes(30));
        properties.getSession().setMaxLifetime(Duration.ofHours(12));

        AuthService authService = new AuthService(
                userMapper, merchantMapper, memberMapper, shopMapper,
                passwordEncoder, sessionStore, contextLoader, accessService, properties);

        long originalLoginAt = Instant.now().getEpochSecond() - Duration.ofHours(11).plusMinutes(50).toSeconds();
        UserSession existingSession = new UserSession();
        existingSession.setUserId(21L);
        existingSession.setMerchantId(301L);
        existingSession.setStoreCode("S1");
        existingSession.setLoginAtEpochSeconds(originalLoginAt);
        when(sessionStore.find("tok-keep")).thenReturn(Optional.of(existingSession));

        IamUser user = new IamUser();
        user.setId(21L);
        user.setUsername("owner-1");
        user.setStatus(IamStatus.ENABLED);
        when(userMapper.selectById(21L)).thenReturn(user);

        IamShop shop2 = new IamShop();
        shop2.setId(2L);
        shop2.setMerchantId(301L);
        shop2.setStoreCode("S2");
        shop2.setStatus(IamStatus.ENABLED);
        when(shopMapper.selectOne(any())).thenReturn(shop2);
        when(contextLoader.load(any())).thenReturn(CurrentUser.builder()
                .userId(21L).username("owner-1").merchantId(301L).storeCode("S2")
                .roles(Set.of(UserRole.USER, UserRole.OWNER)).build());
        when(memberMapper.selectList(any())).thenReturn(List.of());

        UserContext.set(CurrentUser.builder()
                .userId(21L).username("owner-1").merchantId(301L).storeCode("S1")
                .roles(Set.of(UserRole.USER, UserRole.OWNER)).build());

        authService.switchShop("tok-keep", "S2");
        ArgumentCaptor<UserSession> sessionCaptor = ArgumentCaptor.forClass(UserSession.class);
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(sessionStore).save(eq("tok-keep"), sessionCaptor.capture(), ttlCaptor.capture());
        assertEquals(originalLoginAt, sessionCaptor.getValue().getLoginAtEpochSeconds());
        assertTrue(ttlCaptor.getValue().toMinutes() <= 10 && ttlCaptor.getValue().toMinutes() >= 9);

        // 验证 listMembers 走批量查询而非循环 selectById
        IamMerchantMember m1 = new IamMerchantMember();
        m1.setUserId(21L);
        m1.setRole(UserRole.OWNER);
        m1.setStatus(IamStatus.ENABLED);
        IamMerchantMember m2 = new IamMerchantMember();
        m2.setUserId(22L);
        m2.setRole(UserRole.OPERATOR);
        m2.setStatus(IamStatus.ENABLED);
        when(memberMapper.selectList(any())).thenReturn(List.of(m1, m2));

        IamUser u2 = new IamUser();
        u2.setId(22L);
        u2.setUsername("op-2");
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(user, u2));

        List<MemberView> views = authService.listMembers();
        assertEquals(2, views.size());
        assertEquals("owner-1", views.get(0).getUsername());
        assertEquals("op-2", views.get(1).getUsername());
        verify(userMapper).selectBatchIds(any());
        verify(userMapper, never()).selectById(22L);
    }
}
