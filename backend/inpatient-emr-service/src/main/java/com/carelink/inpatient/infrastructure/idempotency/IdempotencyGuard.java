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
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 写操作幂等门禁：Idempotency-Key 长度 1～64；24 小时内同 (actor, operation, key)
 * 且请求体 SHA-256 一致时重放原结果，同键异体抛 50008。operation 必须含目标实体标识。
 *
 * <p>临界区收窄（占位+状态机）：分段锁只包「查既有/占位」与「完成/释放」的短临界区，
 * 业务动作（AI/Feign/长事务）在锁外执行，不再阻塞同分段的其他键。
 * 执行前先落 PENDING 占位（fail-closed：占位落库失败直接报错、不执行业务写），
 * 成功后转 COMPLETED 写结果快照，失败释放占位可同键重试；
 * 并发同键同体等待执行者完成后重放，PENDING 超过租约（执行者疑似崩溃）可接管重执行。</p>
 */
@Component
public class IdempotencyGuard {

    static final Duration TTL = Duration.ofHours(24);
    /** PENDING 占位租约：超过则视为执行者崩溃，允许同键同体接管。须大于最长单次写操作耗时。 */
    static final Duration CLAIM_LEASE = Duration.ofMinutes(10);
    static final int STRIPE_COUNT = 256;
    private static final long POLL_INTERVAL_MS = 200L;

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
        IdempotencyRecord claim = claimOrReplay(actor, operation, idempotencyKey, requestHash);
        if (claim == null) {
            // claimOrReplay 已通过重放返回结果时不会走到这里；保留防御。
            throw new DomainExceptions.IdempotencyConflictException("幂等占位失败，请重试");
        }
        if (!claim.pending()) {
            return replay(claim, requestHash);
        }
        T result;
        try {
            // 业务在分段锁外执行：AI/Feign 长耗时不再阻塞同分段其他键。
            result = action.get();
        } catch (RuntimeException | Error ex) {
            releaseQuietly(claim);
            throw ex;
        }
        Instant completedAt = clock.instant();
        boolean completed;
        synchronized (stripes[stripeIndex(actor, operation, idempotencyKey)]) {
            completed = store.complete(claim.completed(result, completedAt.plus(TTL)));
        }
        if (!completed) {
            // 占位已被接管（执行超过租约）或快照落库失败：不静默返回无幂等保护的结果，
            // 报错让客户端同键重试，重试重放接管结果或重新执行。
            throw new DomainExceptions.IdempotencyConflictException(
                    "幂等结果快照未落库，请以相同 Idempotency-Key 重试");
        }
        return result;
    }

    /**
     * 短临界区内占位或取得既有记录：返回本请求新建的 PENDING 占位，
     * 或既有 COMPLETED 记录（供重放）；并发 PENDING 同体等待其完成/释放/租约过期后重试占位。
     */
    private IdempotencyRecord claimOrReplay(String actor, String operation, String key, String requestHash) {
        long waitDeadlineNanos = System.nanoTime() + CLAIM_LEASE.toNanos();
        while (true) {
            Instant now = clock.instant();
            IdempotencyRecord pending = new IdempotencyRecord(actor, operation, key, requestHash, null,
                    now, now.plus(TTL), IdempotencyRecord.Status.PENDING, UUID.randomUUID().toString());
            Optional<IdempotencyRecord> existing;
            synchronized (stripes[stripeIndex(actor, operation, key)]) {
                existing = store.claim(pending, now);
            }
            if (existing.isEmpty()) {
                return pending;
            }
            IdempotencyRecord found = existing.get();
            if (!found.requestHash().equals(requestHash)) {
                throw new DomainExceptions.IdempotencyConflictException("幂等键复用但请求体不一致");
            }
            if (!found.pending()) {
                return found;
            }
            if (isStale(found, clock.instant())) {
                // 执行者疑似崩溃：释放过期占位后重新占位接管（release 按 token 校验，不误删新占位）。
                synchronized (stripes[stripeIndex(actor, operation, key)]) {
                    store.release(actor, operation, key, found.claimToken());
                }
                continue;
            }
            if (System.nanoTime() >= waitDeadlineNanos) {
                throw new DomainExceptions.IdempotencyConflictException(
                        "相同幂等键的请求正在处理中，请稍后以相同 Idempotency-Key 重试");
            }
            sleepQuietly();
        }
    }

    private boolean isStale(IdempotencyRecord pending, Instant now) {
        return pending.createdAt() == null || !now.isBefore(pending.createdAt().plus(CLAIM_LEASE));
    }

    private void releaseQuietly(IdempotencyRecord claim) {
        try {
            synchronized (stripes[stripeIndex(claim.actor(), claim.operation(), claim.key())]) {
                store.release(claim.actor(), claim.operation(), claim.key(), claim.claimToken());
            }
        } catch (RuntimeException ignored) {
            // 释放失败时占位靠租约过期接管，不掩盖业务原始异常。
        }
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(POLL_INTERVAL_MS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DomainExceptions.IdempotencyConflictException(
                    "等待相同幂等键请求完成时被中断，请以相同 Idempotency-Key 重试");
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
