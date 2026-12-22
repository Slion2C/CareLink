package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * S8 患者过敏状态摘要，对齐 Flyway V5 allergy_profile。
 */
@Data
@TableName("allergy_profile")
public class AllergyProfileEntity {

    @TableId(value = "patient_id", type = IdType.INPUT)
    private Long patientId;

    private String allergyStatus;
    private Long reviewedBy;
    private LocalDateTime reviewedAt;

    @Version
    private Integer version;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
