package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("care_level")
public class CareLevelEntity extends AuditedEntity {

    private String levelCode;
    private String levelName;
    private Integer levelOrder;
    private BigDecimal dailyFee;
    private String description;
    private String status;
    private Integer sortNo;
}
