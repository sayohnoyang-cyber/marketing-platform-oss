package com.sayohno.marketing.coupon.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface IssuedVoucherMapper extends BaseMapper<IssuedVoucher> {
    @Select("""
            SELECT claim_seq FROM issued_voucher
            WHERE user_id = #{userId} AND plan_id = #{planId}
            ORDER BY claim_seq DESC LIMIT 1 FOR UPDATE
            """)
    Integer lockLatestClaimSeq(@Param("userId") long userId, @Param("planId") long planId);

    /**
     * 在 offer_user_quota(user_id, plan_id) 主键点锁保护下使用的覆盖索引只读查询，
     * 避免在 issued_voucher 上加 FOR UPDATE 引发跨用户 InnoDB Gap Lock 1213 死锁。
     */
    @Select("""
            SELECT MAX(claim_seq) FROM issued_voucher
            WHERE user_id = #{userId} AND plan_id = #{planId}
            """)
    Integer selectMaxClaimSeq(@Param("userId") long userId, @Param("planId") long planId);

    @Select("""
            SELECT COUNT(*) FROM issued_voucher v
            JOIN offer_plan p ON p.id = v.plan_id
            WHERE v.user_id = #{userId} AND p.merchant_id = #{merchantId}
            """)
    long countByUserAndMerchant(@Param("userId") long userId, @Param("merchantId") long merchantId);

    @Select("""
            SELECT COUNT(*) FROM issued_voucher v
            JOIN offer_plan p ON p.id = v.plan_id
            WHERE v.user_id = #{userId} AND p.merchant_id = #{merchantId} AND v.status = 'redeemed'
            """)
    long countRedeemedByUserAndMerchant(@Param("userId") long userId, @Param("merchantId") long merchantId);

    /**
     * 批量按券模板汇总直领（inventory_id = 0）已发券数量，消除列表页逐条 COUNT 的 N+1 查询风暴。
     */
    @Select("""
            <script>
            SELECT plan_id AS plan_id, COUNT(*) AS cnt
            FROM issued_voucher
            WHERE inventory_id = 0 AND plan_id IN
            <foreach item="id" collection="planIds" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY plan_id
            </script>
            """)
    List<Map<String, Object>> countDirectClaimedByPlans(@Param("planIds") List<Long> planIds);

    @Select("""
            SELECT id FROM issued_voucher
            WHERE status = 'available' AND usable_until < #{now}
            ORDER BY id
            LIMIT #{limit}
            """)
    List<Long> findOverdueAvailableIds(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("""
            <script>
            UPDATE issued_voucher
            SET status = 'expired', update_time = #{now}
            WHERE status = 'available' AND usable_until &lt; #{now} AND id IN
            <foreach item="id" collection="ids" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int markExpiredBatch(@Param("ids") List<Long> ids, @Param("now") LocalDateTime now);
}
