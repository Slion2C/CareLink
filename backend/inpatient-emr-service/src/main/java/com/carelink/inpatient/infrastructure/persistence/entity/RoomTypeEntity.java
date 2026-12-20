package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("room_type")
public class RoomTypeEntity extends AuditedEntity {

    private String typeCode;
    private String typeName;
    private Integer bedCount;
    private BigDecimal dailyFee;
    private String description;
    private String status;
    private Integer sortNo;
}
