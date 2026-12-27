package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;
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

    /** V17 重启恢复重排入参：病历日期/目标既有病历/附加来源 JSON 数组。 */
    private LocalDate recordDate;

    private Long existingRecordId;

    private String additionalSourceIds;

    /** V18 所有权令牌：派发/恢复 claim 时写入，写回（成功/失败）须校验一致防双写；终态清空。 */
    private String ownerToken;

    /** V18 所有权租约到期（UTC）：未过期时恢复扫描不得接管，过期后可 CAS 接管并换令牌。 */
    private LocalDateTime leaseExpiresAt;
}
