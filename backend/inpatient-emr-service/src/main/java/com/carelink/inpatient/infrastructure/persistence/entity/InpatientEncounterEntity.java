package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inpatient_encounter")
public class InpatientEncounterEntity extends AuditedEntity {

    private String inpatientNo;
    private Long applicationId;
    private Long patientId;
    private Long sourceVisitId;
    private Long admittingDepartmentId;
    private Long wardId;
    private Long roomId;
    private Long bedId;
    private Long attendingDoctorId;
    private Long residentDoctorId;
    private Long primaryNurseId;
    private Long careLevelId;
    private String admissionType;
    private String admissionDiagnosisCode;
    private String admissionDiagnosisName;
    private String status;
    private LocalDateTime admissionTime;
    private LocalDate expectedDischargeDate;
    private LocalDateTime dischargeTime;
    private String closeReason;
    private Long replacedByEncounterId;
    private String reissueReason;
    private String insuranceType;
    private String severity;
    private Long sourceRegistrationId;
}
