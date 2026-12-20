package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("emr_evidence")
public class EmrEvidenceEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long versionId;
    private String sectionCode;
    private String fieldCode;
    private String sourceType;
    private Long sourceId;
    private String sourceVersion;
    private String excerpt;
    private BigDecimal confidence;
    private String locator;
    private String ragDocVersion;
    private String supportStatus;
    private String reviewStatus;
    private Long createdBy;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
