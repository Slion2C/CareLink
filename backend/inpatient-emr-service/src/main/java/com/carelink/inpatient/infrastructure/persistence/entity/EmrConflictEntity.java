package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("emr_conflict")
public class EmrConflictEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long recordId;
    private Long versionId;
    private String sectionCode;
    private String wrongText;
    private String sourceLabel;
    private String actualFact;
    private String suggestedFix;
    private Integer resolved;
    private Long resolvedBy;
    private LocalDateTime resolvedAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
