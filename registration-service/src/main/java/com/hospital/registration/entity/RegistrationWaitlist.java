package com.hospital.registration.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.hospital.registration.enums.Period;
import com.hospital.registration.enums.WaitlistStatus;
import com.hospital.registration.enums.WaitlistType;
import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 候补 / 加号申请（私有实体 E14，表 registration_waitlist）
 *
 * <p>号源不足时的处理载体。type=WAIT_FOR_RELEASE 为等退号候补，按 create_time 先到先得；
 * type=ADD_SLOT 为加号申请，需医生或管理员审批。
 * status=NOTIFIED 的记录对应 1 个已被预留的号源（已从 E12 的 availableQuota 扣减），取消或过期时归还。</p>
 */
@Data
@TableName("registration_waitlist")
public class RegistrationWaitlist implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键ID */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 对外可读的候补编号，如 HB202612190001 */
    private String waitNo;

    /** 用户ID，从登录态取得 */
    private Long userId;

    /** 就诊人ID，患者服务授权校验通过后写入 */
    private Long patientId;

    /** 就诊人姓名快照 */
    private String patientName;

    /** 就诊人手机号快照，仅用于通知 */
    private String patientPhone;

    /** 科室ID（科室服务） */
    private Long deptId;

    /** 科室名称快照 */
    private String deptName;

    /** 医生ID（医生服务） */
    private Long doctorId;

    /** 医生姓名快照 */
    private String doctorName;

    /** 目标排班 E12 */
    private Long scheduleId;

    /** 期望就诊日期（取自排班） */
    private LocalDate visitDate;

    /** 期望时段（取自排班） */
    private Period period;

    /** 候补类型 */
    private WaitlistType type;

    /** 候补状态，默认 QUEUING */
    private WaitlistStatus status;

    /** 申请备注（如加号申请原因） */
    private String remark;

    /** 候补通知时间 */
    private Instant notifyTime;

    /** 确认截止时间，通知时默认为 +30 分钟（可配置） */
    private Instant expireTime;

    /** 转成的挂号单 E13 */
    private Long convertedRegistrationId;

    /** 加号申请被拒绝的原因 */
    private String rejectReason;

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
