package com.carelink.inpatient.infrastructure.idempotency;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 写操作幂等门禁：Idempotency-Key 长度 1～64；24 小时内同 (actor, operation, key)
 * 且请求体 SHA-256 一致时重放原结果，同键异体抛 50008。
 */
@Component
public class IdempotencyGuard {

    static final Duration TTL = Duration.ofHours(24);
    static final int STRIPE_COUNT = 256;

    private final IdempotencyStore store;
    private final Clock clock;
    private final Object[] stripes = new Object[STRIPE_COUNT];

    public IdempotencyGuard(IdempotencyStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new Object();
        }
    }

    public <T> T execute(String actor, String operation, String idempotencyKey, String requestBody, Supplier<T> action) {
        if (idempotencyKey == null || idempotencyKey.isEmpty() || idempotencyKey.length() > 64) {
            throw new DomainExceptions.ValidationException("Idempotency-Key 长度必须为 1～64");
        }
        if (actor == null || operation == null || action == null) {
            throw new DomainExceptions.ValidationException("幂等执行缺少 actor、operation 或动作");
        }
        String requestHash = sha256(requestBody == null ? "" : requestBody);
        synchronized (stripes[stripeIndex(actor, operation, idempotencyKey)]) {
            Instant now = clock.instant();
            Optional<IdempotencyRecord> existing = store.find(actor, operation, idempotencyKey, now);
            if (existing.isPresent()) {
                return replay(existing.get(), requestHash);
            }
            T result = action.get();
            Instant createdAt = clock.instant();
            store.save(new IdempotencyRecord(
                    actor,
                    operation,
                    idempotencyKey,
                    requestHash,
                    result,
                    createdAt,
                    createdAt.plus(TTL)
            ));
            return result;
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T replay(IdempotencyRecord record, String requestHash) {
        if (!record.requestHash().equals(requestHash)) {
            throw new DomainExceptions.IdempotencyConflictException("幂等键复用但请求体不一致");
        }
        return (T) record.result();
    }

    static String sha256(String body) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(hashed.length * 2);
            for (byte value : hashed) {
                builder.append(Character.forDigit((value >> 4) & 0xF, 16));
                builder.append(Character.forDigit(value & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private int stripeIndex(String actor, String operation, String key) {
        int hash = 17;
        hash = 31 * hash + actor.hashCode();
        hash = 31 * hash + operation.hashCode();
        hash = 31 * hash + key.hashCode();
        return Math.floorMod(hash, stripes.length);
    }
}
