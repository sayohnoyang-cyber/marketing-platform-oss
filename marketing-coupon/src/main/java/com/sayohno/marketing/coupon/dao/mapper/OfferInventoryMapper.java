package com.sayohno.marketing.coupon.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sayohno.marketing.coupon.dao.entity.OfferInventory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface OfferInventoryMapper extends BaseMapper<OfferInventory> {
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
