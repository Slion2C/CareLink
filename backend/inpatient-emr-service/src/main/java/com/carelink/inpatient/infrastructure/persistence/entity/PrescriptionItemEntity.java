package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;

/**
 * S6 处方药品明细，对齐 Flyway V5 prescription_item（8 列）。
 */
@Data
@TableName("prescription_item")
public class PrescriptionItemEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long prescriptionId;
    private Long drugId;
    private String drugName;
    private String drugUsage;
    private BigDecimal drugNumber;
    private BigDecimal drugPrice;
    private BigDecimal amount;
}
