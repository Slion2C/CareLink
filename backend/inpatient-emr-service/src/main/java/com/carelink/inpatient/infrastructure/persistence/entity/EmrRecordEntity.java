package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("emr_record")
public class EmrRecordEntity extends AuditedEntity {

    private String recordNo;
    private Long encounterId;
    private Long patientId;
    private String emrCategory;
    private Long registrationId;
    private String recordType;
    private String title;
    private LocalDate recordDate;
    private Integer recordSeq;
    private Long templateId;
    private String templateVersion;
    private Long authorDoctorId;
    private Long departmentId;
    private String status;
    private Long currentVersionId;
    private String creationSource;
    private LocalDateTime signedAt;
    private Long signedBy;
    private LocalDateTime archivedAt;
    private String voidReason;
    private String reviewStage;
    private String dueRule;
    private LocalDateTime dueAt;
    private String qcStatus;
    private String qcReturnReason;
}
