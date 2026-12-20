package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("clinical_pathway")
public class ClinicalPathwayEntity extends AuditedEntity {

    private String code;
    private String name;
    private Long departmentId;
    private String diagnosisCode;
    private String diagnosisName;
    private String pathwayVersion;
    private String status;
    private String description;
    private LocalDate effectiveFrom;
    private LocalDate effectiveTo;
}
