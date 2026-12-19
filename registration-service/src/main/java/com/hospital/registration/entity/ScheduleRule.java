package com.hospital.registration.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.hospital.registration.enums.ParseStatus;
import com.hospital.registration.enums.ScheduleRuleStatus;
import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 排班规则（私有实体 E11，表 schedule_rule）
 *
 * <p>管理员用自然语言描述排班规则，系统解析为结构化规则 ruleJson 后，按周生成排班草稿。
 * 只有草稿或停用状态可修改、删除。</p>
 */
@Data
@TableName(value = "schedule_rule", autoResultMap = true)
public class ScheduleRule implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键ID */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 规则名称 */
    private String ruleName;

    /** 医生ID（医生服务） */
    private Long doctorId;

    /** 科室ID（科室服务；冗余自医生归属，便于按科室筛选） */
    private Long deptId;

    /** 管理员录入的自然语言规则原文 */
    private String ruleText;

    /** 解析后的结构化规则，结构见 ScheduleRuleSpec */
    @TableField(typeHandler = JacksonTypeHandler.class)
    private ScheduleRuleSpec ruleJson;

    /** 解析状态，默认 PENDING */
    private ParseStatus parseStatus;

    /** 解析说明或失败原因，面向管理员展示 */
    private String parseMessage;

    /** 生效开始日期（医院当地日期） */
    private LocalDate effectiveStartDate;

    /** 生效结束日期，空表示长期有效 */
    private LocalDate effectiveEndDate;

    /** 规则状态，默认 DRAFT */
    private ScheduleRuleStatus status;

    /** 创建人ID（排班管理账号） */
    private Long creatorId;

    /** 创建时间 */
    @TableField(fill = FieldFill.INSERT)
    private Instant createTime;

    /** 更新时间 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Instant updateTime;

    /** 逻辑删除，默认 0 */
    @TableLogic
    private Boolean deleted;
}
