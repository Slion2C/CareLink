package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("doctor_assignment")
public class DoctorAssignmentEntity extends AuditedEntity {

    private Long encounterId;
    private Long doctorId;
    private String role;
    private String status;
    private String source;
    private Long recommendationId;
    private Integer workloadSnapshot;
    private String reason;
    private Long assignedBy;
    private LocalDateTime assignedAt;
    private LocalDateTime endedAt;
}
