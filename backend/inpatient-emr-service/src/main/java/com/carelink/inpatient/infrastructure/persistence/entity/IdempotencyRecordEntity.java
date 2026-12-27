package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 写操作幂等占位/快照（Flyway V15/V17）：PENDING 占位执行、COMPLETED 快照 24 小时内重放。 */
@Data
@TableName("idempotency_record")
public class IdempotencyRecordEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String actor;

    private String operation;

    private String idempotencyKey;

    private String requestHash;

    /** PENDING（占位执行中）/ COMPLETED（结果快照可重放）。 */
    private String status;

    /** 占位令牌：仅持有者可转完成/释放，接管过期占位时更换。 */
    private String claimToken;

    private String resultType;

    private String resultJson;

    private LocalDateTime createdAt;

    private LocalDateTime expiresAt;
}
