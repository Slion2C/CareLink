package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 护理级别分期评估（Phase 4 / issue #23，Flyway V11）。
 * effectiveDate 为院内业务日期，护理费按日分段取当日生效的最新一条；
 * assessedAt 为 UTC 评估时刻，同生效日多条时以评估时刻最新为准。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("care_level_assessment")
public class CareLevelAssessmentEntity extends AuditedEntity {

    private Long encounterId;
    private Long careLevelId;
    /** EARLY / PROGRESSIVE / LATE */
    private String stage;
    private String basis;
    private LocalDate effectiveDate;
    private Long assessorId;
    private LocalDateTime assessedAt;
}
