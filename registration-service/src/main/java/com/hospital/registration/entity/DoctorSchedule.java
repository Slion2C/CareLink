package com.hospital.registration.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import com.hospital.registration.enums.Period;
import com.hospital.registration.enums.ScheduleStatus;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * 医生排班 / 号源（私有实体 E12，表 doctor_schedule）
 *
 * <p>医生某日某时段的“商品”：草稿（待上架）→ 已发布（可约）→ 已停诊（下架）/ 已完成。
 * availableQuota 表示当前可对外预约的余号，候补通知预留的号源会先从 availableQuota 扣减。</p>
 */
@Data
@TableName("doctor_schedule")
public class DoctorSchedule implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键ID */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 来源规则 E11，手动补排时为空 */
    private Long ruleId;

    /** 医生ID（医生服务） */
    private Long doctorId;

    /** 医生姓名快照（生成/发布时写入） */
    private String doctorName;

    /** 医生职称快照 */
    private String doctorTitle;

    /** 科室ID（科室服务） */
    private Long deptId;

    /** 科室名称快照 */
    private String deptName;

    /** 号别ID（基础信息 / 物价） */
    private Long registrationLevelId;

    /** 号别名称快照（普通号、专家号等） */
    private String registrationLevelName;

    /** 挂号费快照（元） */
    private BigDecimal registrationFee;

    /** 出诊日期（医院当地日期） */
    private LocalDate scheduleDate;

    /** 时段 */
    private Period period;

    /** 时段开始时刻 */
    private LocalTime startTime;

    /** 时段结束时刻 */
    private LocalTime endTime;

    /** 总号源数，大于 0 */
    private Integer totalQuota;

    /** 剩余可约号源数，0 ≤ availableQuota ≤ totalQuota */
    private Integer availableQuota;

    /** 排班状态，默认 DRAFT */
    private ScheduleStatus status;

    /** 上架发布时间 */
    private Instant publishTime;

    /** 停诊原因，status=SUSPENDED 时有值 */
    private String suspendReason;

    /** 乐观锁版本，默认 0 */
    @Version
    private Integer version;

    /** 创建人ID */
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
