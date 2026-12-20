package com.carelink.inpatient.infrastructure.persistence.entity;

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
    private String externalBatchNo;
    private String settlementNo;
    private String payOrderNo;
    private LocalDateTime submittedAt;
    private LocalDateTime settledAt;
    private String voidReason;
    private Integer selfPayFlag;
    private Integer reimbursableFlag;
}
