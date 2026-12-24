package com.sayohno.marketing.coupon.dao.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户-方案配额点锁锚点实体：用于将异步落库时的行锁粒度从活动级 offer_inventory 收窄到 (user_id, plan_id) 级。
 */
@Data
@TableName("offer_user_quota")
public class OfferUserQuota {
    private Long userId;
    private Long planId;
    private Integer claimSeq;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
