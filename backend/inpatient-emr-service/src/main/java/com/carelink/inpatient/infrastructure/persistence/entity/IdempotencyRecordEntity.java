package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 写操作幂等快照（Flyway V15）：24 小时内同 (actor, operation, key) 重放原结果。 */
@Data
@TableName("idempotency_record")
public class IdempotencyRecordEntity {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String actor;

    private String operation;

    private String idempotencyKey;

    private String requestHash;

    private String resultType;

    private String resultJson;

    private LocalDateTime createdAt;

    private LocalDateTime expiresAt;
}
