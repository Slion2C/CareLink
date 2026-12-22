package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * S10 过敏史变更审计历史，对齐 Flyway V5 allergy_event（仅追加）。
 */
@Data
@TableName("allergy_event")
public class AllergyEventEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long patientId;
    private Long allergyId;
    private Integer profileVersion;
    private String action;
    private Long actorUserId;
    private String reason;
    private String snapshot;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
