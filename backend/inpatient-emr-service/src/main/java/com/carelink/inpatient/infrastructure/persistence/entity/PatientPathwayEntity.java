package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("patient_pathway")
public class PatientPathwayEntity extends AuditedEntity {

    private Long encounterId;
    private Long pathwayId;
    private String pathwayVersion;
    private String diagnosisCode;
    private String status;
    private String source;
    private Long startedBy;
    private LocalDateTime startedAt;
    private LocalDateTime stoppedAt;
    private Long doctorIntentId;
    private String note;
}
