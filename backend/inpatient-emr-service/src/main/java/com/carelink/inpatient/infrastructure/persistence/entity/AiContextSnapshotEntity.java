package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.carelink.inpatient.infrastructure.persistence.type.JsonDocumentTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 上下文快照没有乐观锁版本，也没有 updated_at，不能继承 {@link AuditedEntity}。
 */
@Data
@TableName(value = "ai_context_snapshot", autoResultMap = true)
public class AiContextSnapshotEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long generationId;
    private Long encounterId;
    private Long registrationId;
    private Long consultationId;
    private String snapshotHash;

    @TableField(value = "source_manifest_json", typeHandler = JsonDocumentTypeHandler.class)
    private String sourceManifestJson;

    private Integer tokenCount;
    private String redactionPolicy;
    private String payloadCipher;
    private LocalDateTime expiresAt;
    private Long createdBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
