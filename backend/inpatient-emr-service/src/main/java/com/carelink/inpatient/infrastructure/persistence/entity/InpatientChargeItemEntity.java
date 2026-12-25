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
@TableName("inpatient_charge_item")
public class InpatientChargeItemEntity extends AuditedEntity {

    private String chargeKey;
    private Long encounterId;
    private String sourceType;
    private Long sourceId;
    private String itemCode;
    private String itemName;
    private BigDecimal quantity;
    private String unit;
    private BigDecimal unitPrice;
    private BigDecimal amount;
    private LocalDate chargeDate;
    private String status;
    // 以下结算/作废字段用 ALWAYS 更新策略：作废日费 force 恢复时清 null 必须落库，
    // 默认 NOT_NULL 策略会吞掉 null 导致残留批次号/作废原因。
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String externalBatchNo;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String settlementNo;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String payOrderNo;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime submittedAt;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime settledAt;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String voidReason;
    private Integer selfPayFlag;
    private Integer reimbursableFlag;
    /** 拆分列用 ALWAYS 更新策略：医保待确认时 null 必须能清掉旧的已确认拆分。
     *  费用目录分类，见 ChargeCatalog.Category；存量行由 V10 回填或展示时即时分类。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String category;
    /** 拆分自付金额；医保待确认（PENDING_INSURANCE）时为空，不默认自费。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private BigDecimal selfPayAmount;
    /** 拆分医保报销金额；医保待确认时为空。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private BigDecimal reimbursableAmount;
    /** CONFIRMED / PENDING_INSURANCE；存量未拆分行为空，展示时即时补算。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String splitStatus;
    /** 拆分规则来源，如 EMPLOYEE_MI:0.8 / NON_REIMBURSABLE / PENDING_INSURANCE:COMMERCIAL。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String splitRuleSource;
}
