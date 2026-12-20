package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("execution_task")
public class ExecutionTaskEntity extends AuditedEntity {

    private Long planId;
    private Long encounterId;
    private Long wardId;
    private String taskType;
    private String title;
    private String description;
    private Long assignedNurseId;
    private String shiftCode;
    private LocalDateTime plannedAt;
    private String status;
    private LocalDateTime startedAt;
    private LocalDateTime executedAt;
    private String executionNote;
    private String resultJson;
    private String skipReason;
    private Integer highRisk;
    private Long doubleCheckBy;
    private LocalDateTime doubleCheckAt;
    private BigDecimal points;
}
