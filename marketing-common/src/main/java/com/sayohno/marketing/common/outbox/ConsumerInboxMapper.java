package com.sayohno.marketing.common.outbox;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ConsumerInboxMapper extends BaseMapper<ConsumerInbox> {
    /**
     * 幂等写入消费去重记录：利用 uk_inbox_event 唯一约束静默忽略重复，避免触发异常流与前置 SELECT。
     */
    @Insert("""
            INSERT IGNORE INTO infra_consumer_inbox
            (id, consumer_group, event_id, event_type, create_time)
            VALUES (#{id}, #{consumerGroup}, #{eventId}, #{eventType}, #{createTime})
            """)
    int insertIgnore(ConsumerInbox inbox);

    @Select("""
            SELECT id FROM infra_consumer_inbox
            WHERE create_time < #{cutoff}
            ORDER BY id
            LIMIT #{limit}
            """)
    List<Long> findExpiredIds(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}
