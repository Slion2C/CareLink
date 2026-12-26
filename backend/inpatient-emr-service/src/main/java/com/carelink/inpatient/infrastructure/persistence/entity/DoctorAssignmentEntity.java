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
    /** D-13 主任确认（PENDING→ACTIVE）留痕。 */
    private Long confirmedBy;
    private LocalDateTime confirmedAt;
    /** D-13 被分配医生拒接留痕（状态 REJECTED，重新分配另起一行）。 */
    private Long rejectedBy;
    private LocalDateTime rejectedAt;
    private String rejectReason;
}
