package com.sayohno.marketing.coupon.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sayohno.marketing.coupon.dao.entity.IssuedVoucher;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

@Mapper
public interface IssuedVoucherMapper extends BaseMapper<IssuedVoucher> {
    /**
     * 批量按模板聚合直领已发券数量（inventory_id = 0），用于消除模板分页 N+1 查询。
     */
    @Select("""
            <script>
            SELECT plan_id AS planId, COUNT(*) AS directCount
            FROM issued_voucher
            WHERE inventory_id = 0 AND del_flag = 0 AND plan_id IN
            <foreach collection="planIds" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
            GROUP BY plan_id
            </script>
            """)
    List<PlanDirectClaimSummary> countDirectClaimedByPlanIds(@Param("planIds") Collection<Long> planIds);

    @lombok.Data
    class PlanDirectClaimSummary {
        private Long planId;
        private Integer directCount;
    }
}
