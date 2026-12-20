package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("order_execution_plan")
public class OrderExecutionPlanEntity extends AuditedEntity {

    private Long orderId;
    private Long orderItemId;
    private LocalDate planDate;
    private LocalDateTime plannedTime;
    private Integer sequenceNo;
    private String cycleCode;
    private BigDecimal plannedQuantity;
    private String status;
}
