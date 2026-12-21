package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 病区楼层 CAD 平面图布局。表上没有 version 乐观锁列，按 (ward_id, floor_code) 递增 layout_version 保留历史。
 */
@Data
@TableName("ward_floor_layout")
public class WardFloorLayoutEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long wardId;
    private String floorCode;
    private Integer layoutVersion;

    @TableField("layout_json")
    private String layoutJson;

    @TableField("is_active")
    private Integer isActive;

    private Long updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
