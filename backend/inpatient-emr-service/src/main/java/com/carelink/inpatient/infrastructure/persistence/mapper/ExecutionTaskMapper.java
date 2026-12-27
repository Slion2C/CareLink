package com.carelink.inpatient.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface ExecutionTaskMapper extends BaseMapper<ExecutionTaskEntity> {

    /** 医嘱物化批量插入（多值 INSERT，同事务）；调用方预分配 ID 并填审计时间。 */
    @Insert("""
            <script>
            INSERT INTO execution_task
              (id, plan_id, encounter_id, ward_id, task_type, title, description, assigned_nurse_id,
               shift_code, planned_at, status, high_risk, points,
               created_by, created_at, updated_by, updated_at, version)
            VALUES
            <foreach collection="rows" item="row" separator=",">
              (#{row.id}, #{row.planId}, #{row.encounterId}, #{row.wardId}, #{row.taskType},
               #{row.title}, #{row.description}, #{row.assignedNurseId}, #{row.shiftCode},
               #{row.plannedAt}, #{row.status}, #{row.highRisk}, #{row.points},
               #{row.createdBy}, #{row.createdAt}, #{row.updatedBy}, #{row.updatedAt}, #{row.version})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("rows") List<ExecutionTaskEntity> rows);
}
