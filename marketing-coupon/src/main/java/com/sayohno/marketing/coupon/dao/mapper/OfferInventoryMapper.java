package com.sayohno.marketing.coupon.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Mapper
public interface OfferInventoryMapper extends BaseMapper<OfferInventory> {
    /**
     * 批量按模板聚合投放剩余量与已领量，供分页列表一次性填充，消除 N+1 查询。
     */
    @Select("""
            <script>
            SELECT plan_id AS planId,
                   COALESCE(SUM(CASE WHEN status = 'open' THEN CASE WHEN quantity > claimed_count THEN quantity - claimed_count ELSE 0 END ELSE 0 END), 0) AS openRemaining,
                   COALESCE(SUM(claimed_count), 0) AS claimedTotal
            FROM offer_inventory
            WHERE plan_id IN
            <foreach collection="planIds" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
            GROUP BY plan_id
            </script>
            """)
    List<PlanInventorySummary> summarizeByPlanIds(@Param("planIds") Collection<Long> planIds);

    @lombok.Data
    class PlanInventorySummary {
        private Long planId;
        private Integer openRemaining;
        private Integer claimedTotal;
    }

    /**
     * 通过行级排他锁锁定投放库存行，防止冻结时与并发领券竞态导致凭空归还库存。
     */
    @Select("""
            SELECT id, plan_id, merchant_id, quantity, claimed_count, max_claims_per_user,
                   status, idempotency_key, create_time, update_time
            FROM offer_inventory
            WHERE id = #{id}
            FOR UPDATE
            """)
    OfferInventory selectByIdForUpdate(@Param("id") long id);
    @Update("""
            UPDATE offer_inventory
            SET quantity = quantity + #{delta}, update_time = #{now}
            WHERE id = #{id} AND status = 'open' AND quantity = #{expected}
            """)
    int addQuantity(@Param("id") long id, @Param("delta") int delta, @Param("expected") int expected, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE offer_inventory
            SET quantity = quantity - #{delta}, update_time = #{now}
            WHERE id = #{id} AND status = 'open' AND quantity = #{expected} AND quantity - claimed_count >= #{delta}
            """)
    int reduceQuantity(@Param("id") long id, @Param("delta") int delta, @Param("expected") int expected, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE offer_inventory
            SET claimed_count = claimed_count + 1, update_time = #{now}
            WHERE id = #{id} AND status = 'open' AND claimed_count < quantity
            """)
    int claimOne(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE offer_inventory
            SET quantity = claimed_count, status = 'frozen', update_time = #{now}
            WHERE id = #{id} AND status = 'open'
            """)
    int freeze(@Param("id") long id, @Param("now") LocalDateTime now);
}
