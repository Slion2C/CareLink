package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inpatient_discharge")
public class InpatientDischargeEntity extends AuditedEntity {

    private String dischargeNo;
    private Long encounterId;
    private String status;
    private LocalDate plannedDischargeDate;
    private Long initiatedBy;
    private LocalDateTime initiatedAt;
    private Long completedBy;
    private LocalDateTime completedAt;
    private Long dischargeSummaryRecordId;
    private Long journeySummaryRecordId;
    // 结算字段用 ALWAYS 更新策略：结算建单确定性失败回退未提交时清 null 必须落库，
    // 默认 NOT_NULL 策略会吞掉 null 导致残留批次号、重提走 replay 死锁。
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String settlementNo;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String payOrderNo;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long payerUserId;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private BigDecimal settlementAmount;
    private String settlementStatus;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime settledAt;
    private String cancelReason;
    private String dischargeType;
    private Integer debtWarning;
    private String drgHint;
    private String followUpOwner;
    private String followUpPhone;
    private String consentDocRef;
}
