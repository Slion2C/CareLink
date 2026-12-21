package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 责任护士分区所辖病房，表上只保存 room_id 与 room_no 快照。
 */
@Data
@TableName("nurse_zone_room")
public class NurseZoneRoomEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long zoneId;
    private Long roomId;
    private String roomNo;
}
