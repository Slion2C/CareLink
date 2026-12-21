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
 * 危急值报告：对齐 V1 critical_value_alert DDL。
 * 该表没有 created_by / updated_by，不继承 AuditedEntity。
 */
@Data
@TableName("critical_value_alert")
public class CriticalValueAlertEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String alertNo;
    private Long encounterId;
    private String inpatientNo;
    private String bedNo;
    private String sourceType;
    private String itemName;
    private String valueText;
    private String refRange;
    private LocalDateTime reportedAt;
    private LocalDateTime deadlineAt;
    private String status;
    private Integer escalated;
    private String actionNote;
    private Long handledBy;
    private LocalDateTime handledAt;
    private Long linkedEmrRecordId;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    @Version
    private Integer version;
}
