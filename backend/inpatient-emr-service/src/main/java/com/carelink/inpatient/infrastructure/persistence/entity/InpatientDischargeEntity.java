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
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDate plannedDischargeDate;
    private Long initiatedBy;
    private LocalDateTime initiatedAt;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long completedBy;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime completedAt;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long dischargeSummaryRecordId;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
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
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String cancelReason;
    private String dischargeType;
    private Integer debtWarning;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String drgHint;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String followUpOwner;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String followUpPhone;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String consentDocRef;
    /** D-09 取消后重新发起留痕：上一次取消原因/时间/操作者与重开次数。 */
    private String lastCancelReason;
    private LocalDateTime lastCancelledAt;
    private Long lastCancelledBy;
    private Integer reopenCount;
    /** D-08 发起出院原因（死亡/转院/自动离院必填）。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String initiateReason;
}
