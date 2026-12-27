package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.time.LocalDateTime;

/** 处理计划同步补偿任务（Flyway V17 outbox）：开立事务内落单，失败重试不重复开单。 */
@Data
@TableName("treatment_plan_sync_task")
public class TreatmentPlanSyncTaskEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String dedupeKey;

    private Long registrationId;

    private String syncLine;

    private Long actorId;

    /** PENDING / DONE / FAILED。 */
    private String status;

    private Integer attempts;

    private String lastError;

    private LocalDateTime nextRetryAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    @Version
    private Integer version;
}
