package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * S9 患者过敏明细，对齐 Flyway V5 patient_allergy。
 */
@Data
@TableName("patient_allergy")
public class PatientAllergyEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long patientId;
    private String allergyType;
    private String allergenName;
    private String reaction;
    private String severity;
    private String sourceType;
    private String status;
    private Long recordedBy;
    private Long reviewedBy;
    private LocalDateTime reviewedAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
