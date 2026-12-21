package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("emr_ai_generation")
public class EmrAiGenerationEntity extends AuditedEntity {

    private String generationNo;
    private Long encounterId;
    private String emrCategory;
    private Long registrationId;
    private Long consultationId;
    private Long recordId;
    private Long resultVersionId;
    private Long templateId;
    private String recordType;
    private String instruction;
    private Long requestedBy;
    private Long contextSnapshotId;
    private String promptCode;
    private String promptVersion;
    private String modelName;
    private String status;
    private String progressStage;
    private Integer progressPercent;
    private String errorCode;
    private String errorMessage;
    private Integer tokenIn;
    private Integer tokenOut;
    private Integer durationMs;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private String idempotencyKey;
}
