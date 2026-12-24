package com.sayohno.marketing.identity.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.common.tx.TransactionHooks;
import com.sayohno.marketing.identity.IamStatus;
import com.sayohno.marketing.identity.dao.entity.IamMerchant;
import com.sayohno.marketing.identity.dao.entity.IamUser;
import com.sayohno.marketing.identity.dao.mapper.IamMerchantMapper;
import com.sayohno.marketing.identity.dao.mapper.IamUserMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 面向其他业务模块的账号只读与状态变更服务：封装用户/工作空间状态校验与缓存失效广播，避免外部模块直接耦合 iam Mapper。
 */
@Service
public class IdentityAccountService {
    private final IamUserMapper userMapper;
    private final ObjectProvider<IamMerchantMapper> merchantMapperProvider;
    private final ObjectProvider<IdentityContextLoader> contextLoaderProvider;

    public IdentityAccountService(IamUserMapper userMapper) {
        this(userMapper, null, null);
    }

    @Autowired
    public IdentityAccountService(IamUserMapper userMapper,
                                  ObjectProvider<IamMerchantMapper> merchantMapperProvider,
                                  ObjectProvider<IdentityContextLoader> contextLoaderProvider) {
        this.userMapper = userMapper;
        this.merchantMapperProvider = merchantMapperProvider;
        this.contextLoaderProvider = contextLoaderProvider;
    }

    /**
     * 判断指定用户是否存在且处于启用状态。
     */
    public boolean isUserEnabled(long userId) {
        IamUser account = userMapper.selectById(userId);
        return account != null && account.getStatus() != null && account.getStatus() == IamStatus.ENABLED;
    }

    /**
     * 更新账号启用/停用状态，并在事务提交后跨节点广播清除安全态缓存。
     */
    @Transactional
    public void setUserStatus(long userId, int status) {
        userMapper.update(null, Wrappers.<IamUser>lambdaUpdate()
                .eq(IamUser::getId, userId)
                .set(IamUser::getStatus, status));
        IdentityContextLoader loader = contextLoaderProvider == null ? null : contextLoaderProvider.getIfAvailable();
        if (loader != null) {
            TransactionHooks.afterCommit(() -> loader.evictUser(userId));
        }
    }

    /**
     * 更新工作空间启用/停用状态，并在事务提交后跨节点广播清除工作空间状态与角色缓存。
     */
    @Transactional
    public void setMerchantStatus(long merchantId, int status) {
        IamMerchantMapper merchantMapper = merchantMapperProvider == null ? null : merchantMapperProvider.getIfAvailable();
        if (merchantMapper == null) {
            return;
        }
        merchantMapper.update(null, Wrappers.<IamMerchant>lambdaUpdate()
                .eq(IamMerchant::getId, merchantId)
                .set(IamMerchant::getStatus, status));
        IdentityContextLoader loader = contextLoaderProvider == null ? null : contextLoaderProvider.getIfAvailable();
        if (loader != null) {
            TransactionHooks.afterCommit(() -> loader.evictMerchant(merchantId));
        }
    }
}
