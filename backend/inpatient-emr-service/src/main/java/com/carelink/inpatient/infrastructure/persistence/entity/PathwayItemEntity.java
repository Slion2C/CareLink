package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pathway_item")
public class PathwayItemEntity extends AuditedEntity {

    private Long pathwayId;
    private String category;
    private String title;
    private String description;
    private Integer offsetHours;
    private Integer dueOffsetHours;

    @TableField("is_required")
    private Integer requiredFlag;

    @TableField("condition_json")
    private String conditionJson;

    @TableField("action_json")
    private String actionJson;

    private Integer sortNo;
}
