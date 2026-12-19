package com.hospital.registration.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import com.hospital.registration.enums.PayStatus;
import com.hospital.registration.enums.Period;
import com.hospital.registration.enums.RegistrationSourceType;
import com.hospital.registration.enums.RegistrationStatus;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * 预约挂号单（私有实体 E13，表 registration_order）
 *
 * <p>一张挂号单贯穿扣号建单、支付、签到、就诊、取消/退号、爽约与停诊取消全流程。
 * 状态流转见 docs/yu/预约挂号服务/01_实体类与字段.md 第 4 节。</p>
 */
@Data
@TableName("registration_order")
public class RegistrationOrder implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键ID */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 对外可读的挂号单号，如 GH202612190001 */
    private String orderNo;

    /** 取自请求头 Idempotency-Key，同一用户下唯一 */
    private String idempotencyKey;

    /** 下单用户ID，从登录态或窗口操作员上下文取得 */
    private Long userId;

    /** 就诊人ID，患者服务授权校验通过后写入 */
    private Long patientId;

    /** 就诊人姓名快照 */
    private String patientName;

    /** 就诊人手机号快照，仅用于通知与必要核对 */
    private String patientPhone;

    /** 医生ID（医生服务） */
    private Long doctorId;

    /** 医生姓名快照 */
    private String doctorName;

    /** 医生职称快照 */
    private String doctorTitle;

    /** 科室ID（科室服务） */
    private Long deptId;

    /** 科室名称快照 */
    private String deptName;

    /** 排班 E12（doctor_schedule.id） */
    private Long scheduleId;

    /** 号别ID */
    private Long registrationLevelId;

    /** 号别名称快照 */
    private String registrationLevelName;

    /** 挂号费（元），取自排班快照 */
    private BigDecimal registrationFee;

    /** 就诊日期（医院当地日期） */
    private LocalDate visitDate;

    /** 时段 */
    private Period period;

    /** 时段开始时刻快照 */
    private LocalTime startTime;

    /** 时段结束时刻快照 */
    private LocalTime endTime;

    /** 就诊序号（扣号成功时分配，如 1、2、3） */
    private Integer queueNo;

    /** 缴费单号，创建缴费单后回填（依赖 D08） */
    private String payOrderNo;

    /** 缴费状态，默认 UNPAID */
    private PayStatus payStatus;

    /** 退费单号（退号、改约、停诊退费时记录，依赖 D11） */
    private String refundNo;

    /** 挂号单状态，默认 PENDING_PAYMENT */
    private RegistrationStatus status;

    /** 挂号来源，默认 ONLINE */
    private RegistrationSourceType sourceType;

    /** 仅 sourceType=AI_TRIAGE 时有值，保存导诊结果 ID（导诊 E04）；普通挂号为空 */
    private Long sourceId;

    /** 取消、退号、关闭原因 */
    private String cancelReason;

    /** 支付截止时间，默认建单时 +15 分钟（可配置） */
    private Instant payExpireTime;

    /** 支付成功时间 */
    private Instant paidTime;

    /** 取号/签到时间 */
    private Instant checkInTime;

    /** 就诊完成时间 */
    private Instant visitFinishTime;

    /** 取消或关闭时间 */
    private Instant cancelTime;

    /** 乐观锁版本，默认 0 */
    @Version
    private Integer version;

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
