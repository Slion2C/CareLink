package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("room")
public class RoomEntity extends AuditedEntity {

    private Long wardId;
    private String roomNo;
    private Long roomTypeId;
    private String floorNo;
    private String genderRestriction;
    private String isolationLevel;
    private String status;
}
