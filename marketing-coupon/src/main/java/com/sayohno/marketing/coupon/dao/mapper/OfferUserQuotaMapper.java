package com.sayohno.marketing.coupon.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sayohno.marketing.coupon.dao.entity.OfferUserQuota;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface OfferUserQuotaMapper extends BaseMapper<OfferUserQuota> {

    /**
     * 主事务外以 auto-commit 方式幂等初始化 (user_id, plan_id) 点锁锚点，严禁在主事务内嵌套 REQUIRES_NEW。
     */
    @Insert("""
            INSERT IGNORE INTO offer_user_quota (user_id, plan_id, claim_seq, create_time, update_time)
            VALUES (#{userId}, #{planId}, 0, #{now}, #{now})
            """)
    int insertIgnoreAnchor(@Param("userId") long userId,
                           @Param("planId") long planId,
                           @Param("now") LocalDateTime now);

    /**
     * 在主事务中对 (user_id, plan_id) 锚点加行级排他锁，串行化同一用户对同一方案的并发落库与限领裁决。
     */
    @Select("SELECT * FROM offer_user_quota WHERE user_id = #{userId} AND plan_id = #{planId} FOR UPDATE")
    OfferUserQuota lockByUserAndPlan(@Param("userId") long userId, @Param("planId") long planId);

    @Update("""
            UPDATE offer_user_quota
            SET claim_seq = #{claimSeq}, update_time = #{now}
            WHERE user_id = #{userId} AND plan_id = #{planId}
            """)
    int updateClaimSeq(@Param("userId") long userId,
                       @Param("planId") long planId,
                       @Param("claimSeq") int claimSeq,
                       @Param("now") LocalDateTime now);
}
