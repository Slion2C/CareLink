package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("order_item")
public class OrderItemEntity extends AuditedEntity {

    private Long orderId;
    private String itemType;
    private String itemCode;
    private String itemName;
    private Long externalItemId;
    private String specification;
    private BigDecimal quantity;
    private String unit;
    private BigDecimal unitPrice;
    private BigDecimal amount;
    private String dosage;
    private String dosageUnit;
    private String frequencyCode;
    private String routeCode;
    private Integer durationDays;
    private String detailJson;
    private String status;
    private String cancelReason;
    private Integer highRisk;
    private Integer skinTestRequired;
    private String skinTestResult;
}
