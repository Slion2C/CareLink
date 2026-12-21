package com.carelink.inpatient.infrastructure.persistence.entity;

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
    private String settlementNo;
    private String payOrderNo;
    private Long payerUserId;
    private BigDecimal settlementAmount;
    private String settlementStatus;
    private LocalDateTime settledAt;
    private String cancelReason;
    private String dischargeType;
    private Integer debtWarning;
    private String drgHint;
    private String followUpOwner;
    private String followUpPhone;
    private String consentDocRef;
}
