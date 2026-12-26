package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * D-12 护理任务分派/改派历史：原/新执行人、原/新班次、原因、操作者与时间（created_at）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("nursing_task_reassign_history")
public class NursingTaskReassignHistoryEntity extends AuditedEntity {

    private Long taskId;
    private Long encounterId;
    private Long fromNurseId;
    private Long toNurseId;
    private String fromShiftCode;
    private String toShiftCode;
    private String reason;
    private Long operatorId;
}
