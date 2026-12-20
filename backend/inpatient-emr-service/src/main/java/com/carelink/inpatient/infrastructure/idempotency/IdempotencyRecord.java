package com.carelink.inpatient.infrastructure.idempotency;

import java.time.Instant;

/**
 * 一次写操作的幂等快照。requestHash 是请求体原文的 SHA-256，不在这里做 JSON 规范化。
 */
public record IdempotencyRecord(
        String actor,
        String operation,
        String key,
        String requestHash,
        Object result,
        Instant createdAt,
        Instant expiresAt
) {
}
