package com.sayohno.marketing.common.campaign;

import java.time.LocalDateTime;

public interface DirectClaimGuard {
    void assertDirectClaimAllowed(long templateId);

    /**
     * 校验已关联活动的优惠券模板是否允许修改有效期与每人限领，防止改坏预热或进行中的活动。
     */
    default void assertTemplateRevisionAllowed(long templateId, LocalDateTime validStart, LocalDateTime validEnd, int maxClaimsPerUser) {
    }

    /**
     * 校验已关联活动的优惠券模板是否允许提前终止。
     */
    default void assertTemplateTerminationAllowed(long templateId) {
    }

    /**
     * 券模板内容变更或停发后，通知活动域级联失效所有关联活动的落地页缓存。
     */
    default void onTemplateChanged(long templateId) {
    }
}
