package com.hospital.registration.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.hospital.registration.enums.Period;
import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 停诊记录（私有实体 E15，表 schedule_suspension）
 *
 * <p>停诊（下架）操作的审计记录，只增不改。停诊时同步写 E12 的 status=SUSPENDED 与 suspendReason。</p>
 */
@Data
@TableName("schedule_suspension")
public class ScheduleSuspension implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 主键ID */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 停诊排班 E12 */
    private Long scheduleId;

    /** 医生ID（医生服务） */
    private Long doctorId;

    /** 停诊日期 */
    private LocalDate scheduleDate;

    /** 停诊时段 */
    private Period period;

    /** 停诊原因 */
    private String reason;

    /** 受影响挂号单数，默认 0，处理完成后回填 */
    private Integer affectedOrderCount;

    /** 操作人ID（管理端账号或医生账号） */
    private Long operatorId;

    /** 创建时间 */
    @TableField(fill = FieldFill.INSERT)
    private Instant createTime;

    /** 更新时间（仅随插入写入） */
    @TableField(fill = FieldFill.INSERT)
    private Instant updateTime;
}
