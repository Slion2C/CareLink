package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.DbIdempotencyStore;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyRecord;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyStore;
import com.carelink.inpatient.infrastructure.idempotency.InMemoryIdempotencyStore;
import com.carelink.inpatient.infrastructure.persistence.entity.IdempotencyRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.IdempotencyRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 幂等/并发批次单测：键空间含实体、占位 fail-closed、锁外执行、
 * 过期占位接管、唯一键冲突转 409、床号排序键。
 */
class IdempotencyConcurrencyUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-27T00:00:00Z");

    @Test
    @DisplayName("同 actor 同键不同实体（operation 含实体ID）互不重放、不冲突")
    void sameKeyDifferentEntityIndependent() {
        IdempotencyGuard guard = new IdempotencyGuard(
                new InMemoryIdempotencyStore(Clock.fixed(NOW, ZoneOffset.UTC)),
                Clock.fixed(NOW, ZoneOffset.UTC));
        AtomicInteger executions = new AtomicInteger();
        String first = guard.execute("u1", "charge.submit:1001", "same-key", "body",
                () -> "encounter-1001-" + executions.incrementAndGet());
        String second = guard.execute("u1", "charge.submit:1002", "same-key", "body",
                () -> "encounter-1002-" + executions.incrementAndGet());
        assertThat(first).isEqualTo("encounter-1001-1");
        assertThat(second).isEqualTo("encounter-1002-2");
        // 同实体同键同体重放，不再执行
        String replay = guard.execute("u1", "charge.submit:1001", "same-key", "body",
                () -> "should-not-run-" + executions.incrementAndGet());
        assertThat(replay).isEqualTo(first);
        assertThat(executions.get()).isEqualTo(2);
        // 同实体同键异体冲突
        assertThatThrownBy(() -> guard.execute("u1", "charge.submit:1001", "same-key", "other-body",
                () -> "x")).isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
    }

    @Test
    @DisplayName("占位落库失败 fail-closed：业务动作不执行")
    void claimFailureDoesNotExecuteAction() {
        IdempotencyStore failing = new IdempotencyStore() {
            @Override
            public Optional<IdempotencyRecord> find(String a, String o, String k, Instant now) {
                return Optional.empty();
            }

            @Override
            public Optional<IdempotencyRecord> claim(IdempotencyRecord pending, Instant now) {
                throw new DomainExceptions.ExternalServiceException("幂等占位落库失败");
            }

            @Override
            public boolean complete(IdempotencyRecord completed) {
                return false;
            }

            @Override
            public void release(String a, String o, String k, String token) {
            }

            @Override
            public void save(IdempotencyRecord record) {
            }
        };
        IdempotencyGuard guard = new IdempotencyGuard(failing, Clock.fixed(NOW, ZoneOffset.UTC));
        AtomicInteger executions = new AtomicInteger();
        assertThatThrownBy(() -> guard.execute("u1", "D-01:1", "k1", "body",
                () -> executions.incrementAndGet()))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThat(executions.get()).isZero();
    }

    @Test
    @DisplayName("业务失败释放占位，同键可重试成功")
    void failedActionReleasesClaimForRetry() {
        IdempotencyGuard guard = new IdempotencyGuard(
                new InMemoryIdempotencyStore(Clock.systemUTC()), Clock.systemUTC());
        assertThatThrownBy(() -> guard.execute("u1", "D-01:1", "k-retry", "body", () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        String result = guard.execute("u1", "D-01:1", "k-retry", "body", () -> "ok");
        assertThat(result).isEqualTo("ok");
    }

    @Test
    @DisplayName("并发同键同体只执行一次，等待者重放结果")
    void concurrentSameKeyExecutesOnce() throws Exception {
        IdempotencyGuard guard = new IdempotencyGuard(
                new InMemoryIdempotencyStore(Clock.systemUTC()), Clock.systemUTC());
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> guard.execute("u1", "D-01:1", "k-concurrent", "body", () -> {
                executions.incrementAndGet();
                started.countDown();
                sleep(400);
                return "result";
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Future<String> second = pool.submit(() ->
                    guard.execute("u1", "D-01:1", "k-concurrent", "body", () -> {
                        executions.incrementAndGet();
                        return "duplicate";
                    }));
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo("result");
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo("result");
            assertThat(executions.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("长业务在分段锁外执行：同分段其他键不被阻塞")
    void longActionDoesNotBlockSameStripe() throws Exception {
        IdempotencyGuard guard = new IdempotencyGuard(
                new InMemoryIdempotencyStore(Clock.systemUTC()), Clock.systemUTC());
        // 找与 k-long 同分段的键（分段算法与 IdempotencyGuard.stripeIndex 一致）
        String colliding = null;
        for (int i = 0; i < 100_000 && colliding == null; i++) {
            String candidate = "k-other-" + i;
            if (stripe("u1", "D-01:1", candidate) == stripe("u1", "D-01:1", "k-long")) {
                colliding = candidate;
            }
        }
        assertThat(colliding).isNotNull();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> slow = pool.submit(() -> guard.execute("u1", "D-01:1", "k-long", "body", () -> {
                started.countDown();
                await(release);
                return "slow";
            }));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            String otherKey = colliding;
            Future<String> fast = pool.submit(() ->
                    guard.execute("u1", "D-01:1", otherKey, "body", () -> "fast"));
            // 旧实现分段锁包全程时此处会阻塞到 slow 完成而超时
            assertThat(fast.get(5, TimeUnit.SECONDS)).isEqualTo("fast");
            release.countDown();
            assertThat(slow.get(5, TimeUnit.SECONDS)).isEqualTo("slow");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("PENDING 占位超过租约可被同键同体接管重执行")
    void stalePendingClaimTakenOver() {
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore(Clock.fixed(NOW, ZoneOffset.UTC));
        String hash = sha256OfBody();
        store.claim(new IdempotencyRecord("u1", "D-01:1", "k-stale", hash, null,
                NOW.minus(Duration.ofMinutes(30)), NOW.plus(Duration.ofHours(24)),
                IdempotencyRecord.Status.PENDING, "dead-token"), NOW.minus(Duration.ofMinutes(30)));
        IdempotencyGuard guard = new IdempotencyGuard(store, Clock.fixed(NOW, ZoneOffset.UTC));
        String result = guard.execute("u1", "D-01:1", "k-stale", "body", () -> "recovered");
        assertThat(result).isEqualTo("recovered");
    }

    @Test
    @DisplayName("DB 占位唯一键冲突返回既有记录，不先删后插；查询失败 fail-closed")
    void dbClaimDuplicateReturnsExistingWithoutDelete() {
        AtomicInteger deletes = new AtomicInteger();
        IdempotencyRecordEntity existing = new IdempotencyRecordEntity();
        existing.setActor("u1");
        existing.setOperation("charge.submit:1001");
        existing.setIdempotencyKey("k1");
        existing.setRequestHash("hash1");
        existing.setStatus("PENDING");
        existing.setClaimToken("other-token");
        existing.setCreatedAt(java.time.LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
        existing.setExpiresAt(java.time.LocalDateTime.ofInstant(NOW.plus(Duration.ofHours(24)), ZoneOffset.UTC));
        IdempotencyRecordMapper mapper = (IdempotencyRecordMapper) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IdempotencyRecordMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "insert" -> throw new DuplicateKeyException(
                            "Duplicate entry for key 'uk_idempotency_actor_op_key'");
                    case "selectOne" -> existing;
                    case "delete", "deleteById" -> {
                        deletes.incrementAndGet();
                        yield 1;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        DbIdempotencyStore store = new DbIdempotencyStore(
                mapper, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
        Optional<IdempotencyRecord> claimed = store.claim(new IdempotencyRecord(
                "u1", "charge.submit:1001", "k1", "hash1", null, NOW, NOW.plus(Duration.ofHours(24)),
                IdempotencyRecord.Status.PENDING, "my-token"), NOW);
        assertThat(claimed).isPresent();
        assertThat(claimed.get().pending()).isTrue();
        assertThat(claimed.get().claimToken()).isEqualTo("other-token");
        assertThat(deletes.get()).isZero();

        // save 撞既有 PENDING 不覆盖删除，直接冲突
        assertThatThrownBy(() -> store.save(new IdempotencyRecord(
                "u1", "charge.submit:1001", "k1", "hash1", "result", NOW, NOW.plus(Duration.ofHours(24)))))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(deletes.get()).isZero();
    }

    @Test
    @DisplayName("在院唯一键冲突转 409 且不重试住院号")
    void activePatientDuplicateBecomesStateConflict() {
        AtomicInteger attempts = new AtomicInteger();
        assertThatThrownBy(() -> AdmissionRules.insertRetryingNumber(
                () -> {
                },
                () -> {
                    attempts.incrementAndGet();
                    throw new DuplicateKeyException(
                            "Duplicate entry '10001' for key 'uk_encounter_active_patient'");
                },
                () -> "IP20261227001",
                "住院号已存在",
                "该申请已生成住院记录"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("不能重复收住院");
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("床号排序键字符串序即自然序")
    void bedSortKeyNaturalOrder() {
        List<String> bedNos = List.of("10床", "2床", "501-10", "501-2", "A1", "A10", "A2");
        List<String> sorted = bedNos.stream()
                .sorted(java.util.Comparator.comparing(NaturalOrder::sortKey))
                .toList();
        assertThat(sorted).containsExactly("2床", "10床", "501-2", "501-10", "A1", "A2", "A10");
        assertThat(NaturalOrder.sortKey(null)).isNull();
        assertThat(NaturalOrder.sortKey("  ")).isNull();
    }

    private static int stripe(String actor, String operation, String key) {
        int hash = 17;
        hash = 31 * hash + actor.hashCode();
        hash = 31 * hash + operation.hashCode();
        hash = 31 * hash + key.hashCode();
        return Math.floorMod(hash, 256);
    }

    private static String sha256OfBody() {
        // 与 IdempotencyGuard.sha256("body") 一致，独立计算避免依赖包内可见性
        try {
            byte[] hashed = java.security.MessageDigest.getInstance("SHA-256")
                    .digest("body".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (byte value : hashed) {
                builder.append(Character.forDigit((value >> 4) & 0xF, 16));
                builder.append(Character.forDigit(value & 0xF, 16));
            }
            return builder.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
