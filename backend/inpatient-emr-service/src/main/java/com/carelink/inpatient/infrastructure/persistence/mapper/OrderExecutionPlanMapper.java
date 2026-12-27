package com.carelink.inpatient.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface OrderExecutionPlanMapper extends BaseMapper<OrderExecutionPlanEntity> {

    /** 医嘱物化批量插入（多值 INSERT，同事务）；调用方预分配 ID 并填审计时间。 */
    @Insert("""
            <script>
            INSERT INTO order_execution_plan
              (id, order_id, order_item_id, plan_date, planned_time, sequence_no, cycle_code,
               planned_quantity, status, created_by, created_at, updated_by, updated_at, version)
            VALUES
            <foreach collection="rows" item="row" separator=",">
              (#{row.id}, #{row.orderId}, #{row.orderItemId}, #{row.planDate}, #{row.plannedTime},
               #{row.sequenceNo}, #{row.cycleCode}, #{row.plannedQuantity}, #{row.status},
               #{row.createdBy}, #{row.createdAt}, #{row.updatedBy}, #{row.updatedAt}, #{row.version})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("rows") List<OrderExecutionPlanEntity> rows);
}
