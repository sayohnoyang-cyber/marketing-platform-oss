package com.sayohno.marketing.identity.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.context.UserContext;
import com.sayohno.marketing.common.context.UserRole;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.common.tx.TransactionHooks;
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
import com.sayohno.marketing.identity.web.dto.AddMemberRequest;
import com.sayohno.marketing.identity.web.dto.ChangePasswordRequest;
import com.sayohno.marketing.identity.web.dto.CreateShopRequest;
import com.sayohno.marketing.identity.web.dto.LoginRequest;
import com.sayohno.marketing.identity.web.dto.LoginResponse;
import com.sayohno.marketing.identity.web.dto.MemberView;
import com.sayohno.marketing.identity.web.dto.MembershipView;
import com.sayohno.marketing.identity.web.dto.ProfileView;
import com.sayohno.marketing.identity.web.dto.RegisterRequest;
import com.sayohno.marketing.identity.web.dto.RegisterType;
import com.sayohno.marketing.identity.web.dto.ShopView;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.util.List;
import java.util.UUID;

@Service
public class AuthService {
    private static final char[] SHOP_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();
    private final IamUserMapper userMapper;
    private final IamMerchantMapper merchantMapper;
    private final IamMerchantMemberMapper memberMapper;
    private final IamShopMapper shopMapper;
    private final PasswordEncoder passwordEncoder;
    private final SessionStore sessionStore;
    private final IdentityContextLoader contextLoader;
    private final MerchantAccessService merchantAccessService;
    private final MarketingProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final LoginAttemptLimiter loginAttemptLimiter;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public AuthService(IamUserMapper userMapper,
                       IamMerchantMapper merchantMapper,
                       IamMerchantMemberMapper memberMapper,
                       IamShopMapper shopMapper,
                       PasswordEncoder passwordEncoder,
                       SessionStore sessionStore,
                       IdentityContextLoader contextLoader,
                       MerchantAccessService merchantAccessService,
                       MarketingProperties properties,
                       PlatformTransactionManager transactionManager,
                       ObjectProvider<LoginAttemptLimiter> loginAttemptLimiterProvider) {
        this.userMapper = userMapper;
        this.merchantMapper = merchantMapper;
        this.memberMapper = memberMapper;
        this.shopMapper = shopMapper;
        this.passwordEncoder = passwordEncoder;
        this.sessionStore = sessionStore;
        this.contextLoader = contextLoader;
        this.merchantAccessService = merchantAccessService;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.loginAttemptLimiter = loginAttemptLimiterProvider == null ? null : loginAttemptLimiterProvider.getIfAvailable();
    }

    /**
     * 先在独立事务内完成账号与工作空间落库，事务提交后再签发 Redis 会话，避免回滚产生孤立登录态。
     */
    public LoginResponse register(RegisterRequest request) {
        if (request.getRegisterType() == RegisterType.MERCHANT
                && (request.getMerchantName() == null || request.getMerchantName().isBlank())) {
            throw new BizException(ErrorCode.VALIDATION, "merchantName 不能为空");
        }
        RegisteredAccount created = transactionTemplate.execute(status -> {
            IamUser user = new IamUser();
            user.setUsername(request.getUsername());
            user.setSessionVersion(0L);
            user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
            user.setStatus(IamStatus.ENABLED);
            try {
                userMapper.insert(user);
            } catch (DataIntegrityViolationException exception) {
                throw new BizException(ErrorCode.CONFLICT, "用户名已存在");
            }
            Long merchantId = null;
            String storeCode = null;
            if (request.getRegisterType() == RegisterType.WORKSPACE) {
                IamMerchant workspace = new IamMerchant();
                workspace.setName(request.getUsername());
                workspace.setOwnerUserId(user.getId());
                workspace.setStatus(IamStatus.ENABLED);
                merchantMapper.insert(workspace);
                // 同步写入成员表，消除 WORKSPACE 与 MERCHANT 双轨归属割裂导致 listMembers 漏掉 OWNER 的问题。
                insertMember(workspace.getId(), user.getId(), UserRole.OWNER);
                merchantId = workspace.getId();
            } else if (request.getRegisterType() == RegisterType.MERCHANT) {
                IamMerchant merchant = new IamMerchant();
                merchant.setName(request.getMerchantName().trim());
                merchant.setStatus(IamStatus.ENABLED);
                merchantMapper.insert(merchant);
                insertMember(merchant.getId(), user.getId(), UserRole.OWNER);
                String shopName = request.getShopName() == null || request.getShopName().isBlank()
                        ? request.getMerchantName().trim()
                        : request.getShopName().trim();
                storeCode = insertShop(merchant.getId(), shopName).getStoreCode();
                merchantId = merchant.getId();
            }
            return new RegisteredAccount(user, merchantId, storeCode);
        });
        if (created == null) {
            throw new BizException(ErrorCode.SYSTEM, "注册账号失败");
        }
        return issueLogin(created.user(), created.merchantId(), created.storeCode());
    }

    public LoginResponse login(LoginRequest request) {
        if (loginAttemptLimiter != null) {
            loginAttemptLimiter.assertAllowed(request.getUsername());
        }
        IamUser user = userMapper.selectOne(Wrappers.<IamUser>lambdaQuery()
                .eq(IamUser::getUsername, request.getUsername()));
        if (user == null || !passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            if (loginAttemptLimiter != null) {
                loginAttemptLimiter.recordFailure(request.getUsername());
            }
            throw new BizException(ErrorCode.BAD_CREDENTIAL);
        }
        if (user.getStatus() == null || user.getStatus() != IamStatus.ENABLED) {
            throw new BizException(ErrorCode.DISABLED);
        }
        if (loginAttemptLimiter != null) {
            loginAttemptLimiter.clear(request.getUsername());
        }
        List<IamMerchantMember> memberships = memberMapper.activeMemberships(user.getId());
        IamMerchant owned = merchantMapper.selectOne(Wrappers.<IamMerchant>lambdaQuery()
                .eq(IamMerchant::getOwnerUserId, user.getId())
                .eq(IamMerchant::getStatus, IamStatus.ENABLED));
        Long merchantId = owned != null ? owned.getId() : memberships.isEmpty() ? null : memberships.get(0).getMerchantId();
        String storeCode = merchantId == null ? null : firstShopNumber(merchantId);
        return issueLogin(user, merchantId, storeCode);
    }

    public void logout(String token) {
        if (token != null) {
            sessionStore.delete(token);
        }
    }

    @Transactional
    public void changePassword(ChangePasswordRequest request) {
        CurrentUser current = UserContext.require();
        IamUser user = userMapper.selectById(current.getUserId());
        if (user == null || user.getStatus() == null || user.getStatus() != IamStatus.ENABLED) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "账号不可用");
        }
        String limitKey = "pwd:" + user.getUsername();
        if (loginAttemptLimiter != null) {
            loginAttemptLimiter.assertAllowed(limitKey);
        }
        if (!passwordEncoder.matches(request.getOldPassword(), user.getPasswordHash())) {
            if (loginAttemptLimiter != null) {
                loginAttemptLimiter.recordFailure(limitKey);
            }
            throw new BizException(ErrorCode.VALIDATION, "当前密码不正确");
        }
        if (loginAttemptLimiter != null) {
            loginAttemptLimiter.clear(limitKey);
        }
        if (passwordEncoder.matches(request.getNewPassword(), user.getPasswordHash())) {
            throw new BizException(ErrorCode.VALIDATION, "新密码不能与当前密码相同");
        }
        // 旧版本作为更新条件，避免两个同时通过旧密码校验的请求相互覆盖。
        int updated = userMapper.update(null, Wrappers.<IamUser>lambdaUpdate()
                .eq(IamUser::getId, user.getId())
                .eq(IamUser::getSessionVersion, user.getSessionVersion())
                .set(IamUser::getPasswordHash, passwordEncoder.encode(request.getNewPassword()))
                .setIncrBy(IamUser::getSessionVersion, 1));
        if (updated != 1) {
            throw new BizException(ErrorCode.CONFLICT, "密码已变更，请重新登录");
        }
        // 仅在事务提交后清理并广播失效，确保回滚时不会污染其他设备的有效会话。
        long uid = user.getId();
        TransactionHooks.afterCommit(() -> contextLoader.evictUser(uid));
    }

    public ProfileView profile() {
        CurrentUser current = UserContext.require();
        return ProfileView.builder()
                .userId(String.valueOf(current.getUserId()))
                .username(current.getUsername())
                .merchantId(current.getMerchantId() == null ? null : String.valueOf(current.getMerchantId()))
                .storeCode(current.getStoreCode())
                .roles(List.copyOf(current.getRoles()))
                .build();
    }

    public LoginResponse switchMerchant(String token, Long merchantId) {
        CurrentUser current = UserContext.require();
        IamMerchantMember member = memberMapper.selectOne(Wrappers.<IamMerchantMember>lambdaQuery()
                .eq(IamMerchantMember::getUserId, current.getUserId())
                .eq(IamMerchantMember::getMerchantId, merchantId)
                .eq(IamMerchantMember::getStatus, IamStatus.ENABLED));
        IamMerchant workspace = merchantMapper.selectById(merchantId);
        if (workspace == null || !Integer.valueOf(IamStatus.ENABLED).equals(workspace.getStatus())) {
            throw new BizException(ErrorCode.FORBIDDEN, "不能访问这个工作空间");
        }
        boolean owner = current.getUserId().equals(workspace.getOwnerUserId());
        if (!owner && (member == null || !UserRole.merchantRole(member.getRole()))) {
            throw new BizException(ErrorCode.FORBIDDEN, "不能访问这个工作空间");
        }
        return switchContext(token, current, merchantId, firstShopNumber(merchantId));
    }

    public LoginResponse switchShop(String token, String storeCode) {
        IamShop shop = merchantAccessService.requireShop(storeCode);
        CurrentUser current = UserContext.require();
        return switchContext(token, current, current.getMerchantId(), shop.getStoreCode());
    }

    public List<ShopView> listShops() {
        CurrentUser current = merchantAccessService.requireMerchant();
        return shopMapper.selectList(Wrappers.<IamShop>lambdaQuery()
                        .eq(IamShop::getMerchantId, current.getMerchantId())
                        .orderByAsc(IamShop::getId))
                .stream()
                .map(this::toShop)
                .toList();
    }

    public ShopView createShop(CreateShopRequest request) {
        CurrentUser current = merchantAccessService.requireOwner();
        return toShop(insertShop(current.getMerchantId(), request.getName().trim()));
    }

    public ShopView getShop(String storeCode) {
        return toShop(merchantAccessService.requireShop(storeCode));
    }

    public List<MemberView> listMembers() {
        CurrentUser current = merchantAccessService.requireMerchant();
        List<IamMerchantMember> members = memberMapper.selectList(Wrappers.<IamMerchantMember>lambdaQuery()
                .eq(IamMerchantMember::getMerchantId, current.getMerchantId())
                .orderByAsc(IamMerchantMember::getId));
        if (members.isEmpty()) {
            return List.of();
        }
        // 批量加载成员对应的用户信息，消除循环 selectById 带来的 N+1 查询
        List<Long> userIds = members.stream().map(IamMerchantMember::getUserId).distinct().toList();
        java.util.Map<Long, IamUser> userMap = userMapper.selectBatchIds(userIds).stream()
                .collect(java.util.stream.Collectors.toMap(IamUser::getId, user -> user, (left, right) -> left));
        return members.stream().map(member -> {
            IamUser user = userMap.get(member.getUserId());
            return MemberView.builder()
                    .userId(String.valueOf(member.getUserId()))
                    .username(user == null ? null : user.getUsername())
                    .role(member.getRole())
                    .status(member.getStatus())
                    .build();
        }).toList();
    }

    @Transactional
    public MemberView addMember(AddMemberRequest request) {
        CurrentUser current = merchantAccessService.requireOwner();
        if (!UserRole.merchantRole(request.getRole())) {
            throw new BizException(ErrorCode.VALIDATION, "角色只能是 OWNER 或 OPERATOR");
        }
        IamUser user = userMapper.selectOne(Wrappers.<IamUser>lambdaQuery()
                .eq(IamUser::getUsername, request.getUsername()));
        if (user == null || user.getStatus() == null || user.getStatus() != IamStatus.ENABLED) {
            throw new BizException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        try {
            insertMember(current.getMerchantId(), user.getId(), request.getRole());
        } catch (DataIntegrityViolationException exception) {
            throw new BizException(ErrorCode.CONFLICT, "用户已是该商家成员");
        }
        long uid = user.getId();
        TransactionHooks.afterCommit(() -> contextLoader.evictUser(uid));
        return MemberView.builder()
                .userId(String.valueOf(user.getId()))
                .username(user.getUsername())
                .role(request.getRole())
                .status(IamStatus.ENABLED)
                .build();
    }

    private LoginResponse issueLogin(IamUser user, Long merchantId, String storeCode) {
        UserSession session = new UserSession();
        session.setUserId(user.getId());
        // 使用校验密码时读取的版本，并发改密后不能给旧密码签发新版本令牌。
        session.setSessionVersion(user.getSessionVersion());
        session.setLoginAtEpochSeconds(java.time.Instant.now().getEpochSecond());
        return saveContext(newToken(), session, merchantId, storeCode);
    }

    private record RegisteredAccount(IamUser user, Long merchantId, String storeCode) {
    }

    private LoginResponse switchContext(String token, CurrentUser current, Long merchantId, String storeCode) {
        UserSession session = sessionStore.find(token)
                .filter(value -> current.getUserId().equals(value.getUserId()) && !contextLoader.isRevoked(value))
                .orElseThrow(() -> new BizException(ErrorCode.UNAUTHORIZED));
        // 切换操作只改变工作空间或门店，沿用原认证版本和首次登录时间。
        return saveContext(token, session, merchantId, storeCode);
    }

    private LoginResponse saveContext(String token, UserSession session, Long merchantId, String storeCode) {
        session.setMerchantId(merchantId);
        session.setStoreCode(storeCode);
        CurrentUser current = contextLoader.load(session);
        if (current == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        sessionStore.save(token, session, properties.getSession().getTtl());
        return LoginResponse.builder()
                .token(token)
                .userId(String.valueOf(current.getUserId()))
                .username(current.getUsername())
                .merchantId(current.getMerchantId() == null ? null : String.valueOf(current.getMerchantId()))
                .storeCode(current.getStoreCode())
                .roles(List.copyOf(current.getRoles()))
                .memberships(membershipViews(current.getUserId()))
                .build();
    }

    private List<MembershipView> membershipViews(Long userId) {
        List<MembershipView> views = new java.util.ArrayList<>();
        java.util.Set<Long> seenMerchantIds = new java.util.HashSet<>();
        IamMerchant owned = merchantMapper.selectOne(Wrappers.<IamMerchant>lambdaQuery()
                .eq(IamMerchant::getOwnerUserId, userId).eq(IamMerchant::getStatus, IamStatus.ENABLED));
        if (owned != null && seenMerchantIds.add(owned.getId())) {
            views.add(MembershipView.builder().merchantId(String.valueOf(owned.getId()))
                    .merchantName(owned.getName()).role(UserRole.OWNER).build());
        }
        List<IamMerchantMember> memberships = memberMapper.activeMemberships(userId);
        if (!memberships.isEmpty()) {
            // 批量加载成员关联的工作空间名称，避免循环单条查询 N+1，并按工作空间去重。
            List<Long> merchantIds = memberships.stream()
                    .map(IamMerchantMember::getMerchantId)
                    .filter(id -> !seenMerchantIds.contains(id))
                    .distinct()
                    .toList();
            if (!merchantIds.isEmpty()) {
                java.util.Map<Long, IamMerchant> merchantMap = merchantMapper.selectBatchIds(merchantIds).stream()
                        .collect(java.util.stream.Collectors.toMap(IamMerchant::getId, item -> item, (left, right) -> left));
                for (IamMerchantMember member : memberships) {
                    if (!seenMerchantIds.add(member.getMerchantId())) {
                        continue;
                    }
                    IamMerchant merchant = merchantMap.get(member.getMerchantId());
                    views.add(MembershipView.builder()
                            .merchantId(String.valueOf(member.getMerchantId()))
                            .merchantName(merchant == null ? null : merchant.getName())
                            .role(member.getRole())
                            .build());
                }
            }
        }
        return views;
    }

    private String firstShopNumber(Long merchantId) {
        IamShop shop = shopMapper.selectOne(Wrappers.<IamShop>lambdaQuery()
                .eq(IamShop::getMerchantId, merchantId)
                .eq(IamShop::getStatus, IamStatus.ENABLED)
                .orderByAsc(IamShop::getId)
                .last("limit 1"));
        return shop == null ? null : shop.getStoreCode();
    }

    private void insertMember(Long merchantId, Long userId, String role) {
        IamMerchantMember member = new IamMerchantMember();
        member.setMerchantId(merchantId);
        member.setUserId(userId);
        member.setRole(role);
        member.setStatus(IamStatus.ENABLED);
        memberMapper.insert(member);
    }

    private IamShop insertShop(Long merchantId, String name) {
        IamShop shop = new IamShop();
        shop.setMerchantId(merchantId);
        shop.setStoreCode(newShopNumber());
        shop.setName(name);
        shop.setStatus(IamStatus.ENABLED);
        try {
            shopMapper.insert(shop);
        } catch (DataIntegrityViolationException exception) {
            throw new BizException(ErrorCode.CONFLICT, "店铺编号冲突，请重试");
        }
        return shop;
    }

    private ShopView toShop(IamShop shop) {
        return ShopView.builder()
                .id(String.valueOf(shop.getId()))
                .merchantId(String.valueOf(shop.getMerchantId()))
                .storeCode(shop.getStoreCode())
                .name(shop.getName())
                .status(shop.getStatus())
                .build();
    }

    private String newToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private String newShopNumber() {
        char[] value = new char[12];
        for (int i = 0; i < value.length; i++) {
            value[i] = SHOP_ALPHABET[random.nextInt(SHOP_ALPHABET.length)];
        }
        return "S" + new String(value);
    }
}
