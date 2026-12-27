package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.time.LocalDateTime;

/** 通用补偿任务（Flyway V19 outbox）：归档/退款/通知部分失败落单，指数退避重试，超限死信。 */
@Data
@TableName("compensation_task")
public class CompensationTaskEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** ARCHIVE_UPLOAD / REFUND_DISCHARGE / REFUND_EXAM / NOTIFICATION。 */
    private String taskType;

    private String dedupeKey;

    private String payloadJson;

    /** PENDING / RUNNING / DONE / FAILED（死信）。 */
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
