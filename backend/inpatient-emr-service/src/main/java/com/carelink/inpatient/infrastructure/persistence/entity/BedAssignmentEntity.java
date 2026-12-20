package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("bed_assignment")
public class BedAssignmentEntity extends AuditedEntity {

    private Long encounterId;
    private Long bedId;
    private Long wardId;
    private Long roomId;
    private String assignmentType;
    private String status;
    private String reason;
    private Long recommendationId;
    private Long assignedBy;
    private LocalDateTime reservedAt;
    private LocalDateTime startedAt;
    private LocalDateTime endedAt;
    private Long endedBy;
    private String approvalLevel;
    private Long secondaryApprovedBy;
    private LocalDateTime secondaryApprovedAt;
}
