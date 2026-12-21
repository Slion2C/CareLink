package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 责任护士分区。表上没有 version / created_by，不能套用审计基类。
 */
@Data
@TableName("nurse_zone")
public class NurseZoneEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long wardId;
    private String zoneCode;
    private String zoneName;
    private Long primaryNurseId;
    private String primaryNurseName;
    private Integer allowSoloHighRisk;
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
