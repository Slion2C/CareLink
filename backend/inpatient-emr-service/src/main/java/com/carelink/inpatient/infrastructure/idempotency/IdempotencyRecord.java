package com.carelink.inpatient.infrastructure.idempotency;

import java.time.Instant;

/**
 * 一次写操作的幂等快照。requestHash 是请求体原文的 SHA-256，不在这里做 JSON 规范化。
 *
 * <p>状态机（V17）：执行前先以 {@link Status#PENDING} 占位落库（fail-closed，
 * 占位失败不执行写操作），业务在分段锁外执行，成功后以同一 claimToken
 * 转 {@link Status#COMPLETED} 并写入结果快照；业务抛错则释放占位，
 * 同键可重试。PENDING 超过占位租约视为执行者已崩溃，可被同键同体请求接管。</p>
 */
public record IdempotencyRecord(
        String actor,
        String operation,
        String key,
        String requestHash,
        Object result,
        Instant createdAt,
        Instant expiresAt,
        Status status,
        String claimToken
) {

    public enum Status {
        PENDING,
        COMPLETED
    }

    /** 兼容既有构造：已完成快照（无占位令牌）。 */
    public IdempotencyRecord(
            String actor,
            String operation,
            String key,
            String requestHash,
            Object result,
            Instant createdAt,
            Instant expiresAt
    ) {
        this(actor, operation, key, requestHash, result, createdAt, expiresAt, Status.COMPLETED, null);
    }

    public boolean pending() {
        return status == Status.PENDING;
    }

    public IdempotencyRecord completed(Object completedResult, Instant completedExpiresAt) {
        return new IdempotencyRecord(actor, operation, key, requestHash, completedResult,
                createdAt, completedExpiresAt, Status.COMPLETED, claimToken);
    }
}
