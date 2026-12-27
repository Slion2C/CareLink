package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 住院域本地审计记录（Flyway V20 audit_log）：关键写操作留痕，
 * 只记操作者/动作/业务对象/追踪号，不携带病历原文或患者姓名。
 */
@Data
@TableName("audit_log")
public class AuditLogEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 操作者账号 ID；无登录上下文的系统动作为 SYSTEM。 */
    private String actorId;

    /** 动作编码，如 ADMISSION_ACCEPT / DISCHARGE_COMPLETE / EMR_SIGN。 */
    private String action;

    /** 业务类型，如 ENCOUNTER / ORDER / EMR_RECORD。 */
    private String bizType;

    /** 业务对象编号（字符串形式，与 HTTP 传输口径一致）。 */
    private String bizId;

    private String traceId;

    /** 发生时间（UTC）。 */
    private LocalDateTime occurredAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
