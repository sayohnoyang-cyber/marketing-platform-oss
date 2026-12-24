package com.sayohno.marketing.coupon.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sayohno.marketing.coupon.dao.entity.ClaimTicket;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface ClaimTicketMapper extends BaseMapper<ClaimTicket> {
    @Select("SELECT * FROM claim_ticket WHERE id = #{id} FOR UPDATE")
    ClaimTicket lockById(@Param("id") long id);

    /**
     * 预扣前置短事务专用：一次性插入 RESERVED 态票据与归因三列；唯一键冲突在 MySQL/H2 下均稳定返回 0。
     */
    @Insert("""
            INSERT IGNORE INTO claim_ticket (
                id, user_id, plan_id, inventory_id, activity_id, channel_id, visit_id,
                request_id, request_hash, issuer_scope, status, claim_seq, alloc_receive_count,
                redis_applied, reservation_token, lease_until, create_time, update_time
            ) VALUES (
                #{id}, #{userId}, #{planId}, #{inventoryId}, #{activityId}, #{channelId}, #{visitId},
                #{requestId}, #{requestHash}, #{issuerScope}, 'reserved', #{claimSeq}, #{allocReceiveCount},
                1, #{reservationToken}, #{leaseUntil}, #{now}, #{now}
            )
            """)
    int insertReservedIgnore(@Param("id") long id,
                             @Param("userId") long userId,
                             @Param("planId") long planId,
                             @Param("inventoryId") long inventoryId,
                             @Param("activityId") Long activityId,
                             @Param("channelId") Long channelId,
                             @Param("visitId") Long visitId,
                             @Param("requestId") String requestId,
                             @Param("requestHash") String requestHash,
                             @Param("issuerScope") String issuerScope,
                             @Param("claimSeq") int claimSeq,
                             @Param("allocReceiveCount") Integer allocReceiveCount,
                             @Param("reservationToken") String reservationToken,
                             @Param("leaseUntil") LocalDateTime leaseUntil,
                             @Param("now") LocalDateTime now);

    /**
     * Sweeper 孤儿预扣判死专用：写入 Fencing Tombstone（FAILED + redis_applied=1），封死迟到线程幽灵落库。
     */
    @Insert("""
            INSERT IGNORE INTO claim_ticket (
                id, user_id, plan_id, inventory_id,
                request_id, request_hash, issuer_scope, status,
                redis_applied, failure_reason, create_time, update_time
            ) VALUES (
                #{id}, #{userId}, #{planId}, #{inventoryId},
                #{requestId}, #{requestHash}, #{issuerScope}, 'failed',
                1, #{failureReason}, #{now}, #{now}
            )
            """)
    int insertTombstoneIgnore(@Param("id") long id,
                              @Param("userId") long userId,
                              @Param("planId") long planId,
                              @Param("inventoryId") long inventoryId,
                              @Param("requestId") String requestId,
                              @Param("requestHash") String requestHash,
                              @Param("issuerScope") String issuerScope,
                              @Param("failureReason") String failureReason,
                              @Param("now") LocalDateTime now);

    /**
     * Sweeper 释放孤儿预扣后立即清零 redis_applied，避免 recoverStuck 重复扫描该失败行。
     */
    @Update("""
            UPDATE claim_ticket
            SET redis_applied = 0, update_time = #{now}
            WHERE id = #{id} AND status = 'failed' AND redis_applied = 1
            """)
    int clearRedisApplied(@Param("id") long id, @Param("now") LocalDateTime now);

    /**
     * reopenFailed 专用：仅当历史失败行已清零 redis_applied 时物理删除，以便以新 tid 重新插入并保持 K4 == ticket.id 不变量。
     */
    @Delete("""
            DELETE FROM claim_ticket
            WHERE id = #{id} AND status = 'failed' AND redis_applied = 0
            """)
    int deleteFailedUnapplied(@Param("id") long id);

    @Update("""
            UPDATE claim_ticket
            SET status = 'succeeded', voucher_id = #{voucherId}, claim_seq = #{seq}, redis_applied = 1,
                reservation_token = NULL, lease_until = NULL, failure_reason = NULL, update_time = #{now}
            WHERE id = #{id} AND reservation_token = #{token} AND status = 'reserved'
            """)
    int succeed(@Param("id") long id, @Param("token") String token, @Param("voucherId") long voucherId,
                @Param("seq") int seq, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE claim_ticket SET status = 'pending', redis_applied = 0, reservation_token = NULL,
                lease_until = NULL, claim_seq = NULL, alloc_receive_count = NULL, failure_reason = NULL, update_time = #{now}
            WHERE id = #{id} AND status = 'failed'
            """)
    int reopenFailed(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE claim_ticket
            SET reservation_token = #{token}, lease_until = #{leaseUntil}, update_time = #{now}
            WHERE id = #{id}
              AND status IN ('pending', 'reserved')
              AND (reservation_token IS NULL OR reservation_token = #{token} OR lease_until IS NULL OR lease_until < #{now})
            """)
    int acquireLease(@Param("id") long id,
                     @Param("token") String token,
                     @Param("leaseUntil") LocalDateTime leaseUntil,
                     @Param("now") LocalDateTime now);

    @Update("""
            UPDATE claim_ticket
            SET status = 'reserved', claim_seq = #{count}, alloc_receive_count = #{allocCount}, redis_applied = 1, update_time = #{now}
            WHERE id = #{id} AND reservation_token = #{token} AND status IN ('pending', 'reserved')
            """)
    int markReserved(@Param("id") long id,
                     @Param("token") String token,
                     @Param("count") int count,
                     @Param("allocCount") Integer allocCount,
                     @Param("now") LocalDateTime now);

    @Update("""
            UPDATE claim_ticket
            SET status = 'failed', redis_applied = 1, reservation_token = NULL, lease_until = NULL,
                failure_reason = #{failureReason}, update_time = #{now}
            WHERE id = #{id} AND reservation_token = #{token} AND status IN ('pending', 'reserved')
            """)
    int markFailed(@Param("id") long id,
                   @Param("token") String token,
                   @Param("failureReason") String failureReason,
                   @Param("now") LocalDateTime now);
}
