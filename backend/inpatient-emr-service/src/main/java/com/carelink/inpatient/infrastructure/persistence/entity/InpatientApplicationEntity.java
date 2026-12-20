package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inpatient_application")
public class InpatientApplicationEntity extends AuditedEntity {

    private String applyNo;
    private Long patientId;
    private Long sourceVisitId;
    private String sourceType;
    private Long applicantDoctorId;
    private Long applicantDepartmentId;
    private Long targetDepartmentId;
    private String preliminaryDiagnosisCode;
    private String preliminaryDiagnosisName;
    private String admissionReason;
    private String priority;
    private Long expectedCareLevelId;
    private Long preferredRoomTypeId;
    private Integer isolationRequired;
    private String isolationType;
    private String status;
    private LocalDateTime submittedAt;
    private LocalDateTime acceptedAt;
    private Long acceptedBy;
    private LocalDateTime rejectedAt;
    private String rejectReason;
    private LocalDateTime cancelledAt;
    private String cancelReason;
    private Long currentEncounterId;
    private Integer greenChannel;
    private Integer missingInfoFlag;
    private String severity;
    private String insuranceType;
    private Integer insuranceOverridden;
    private Long sourceRegistrationId;
}
