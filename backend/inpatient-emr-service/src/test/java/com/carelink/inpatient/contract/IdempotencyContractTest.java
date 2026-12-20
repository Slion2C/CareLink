package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.idempotency.InMemoryIdempotencyStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGY 幂等契约红灯测试（严禁 Grok 删改断言）：
 * 对齐 v1.3 联合设计：Idempotency-Key 长度 1~64，24 小时内同键同体返回原结果，同键异体抛 409 / 50008。
 */
class IdempotencyContractTest {

    @Test
    @DisplayName("缺失或超长（>64）的 Idempotency-Key 应触发参数校验失败（50001）")
    void invalidIdempotencyKeyShouldBeRejected() {
        IdempotencyGuard guard = new IdempotencyGuard(new InMemoryIdempotencyStore(), Clock.systemUTC());

        assertThatThrownBy(() -> guard.execute("u1", "A-01", "", "{\"a\":1}", () -> "ok"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> guard.execute("u1", "A-01", "k".repeat(65), "{\"a\":1}", () -> "ok"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    @DisplayName("24 小时内同调用者、同操作、同键且请求体一致应重放原结果而不重复执行")
    void sameKeyAndSameBodyShouldReplayOriginalResult() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-20T09:00:00Z"), ZoneOffset.UTC);
        IdempotencyGuard guard = new IdempotencyGuard(new InMemoryIdempotencyStore(), fixed);
        AtomicInteger counter = new AtomicInteger(0);

        String first = guard.execute("u1", "A-01", "idem-key-001", "{\"patientId\":\"10001\"}",
                () -> "result-" + counter.incrementAndGet());
        String second = guard.execute("u1", "A-01", "idem-key-001", "{\"patientId\":\"10001\"}",
                () -> "result-" + counter.incrementAndGet());

        assertThat(first).isEqualTo("result-1");
        assertThat(second).isEqualTo("result-1");
        assertThat(counter.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("同键但请求体不同应抛出 IdempotencyConflictException（HTTP 409 / 50008）")
    void sameKeyWithDifferentBodyShouldThrow50008() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-20T09:00:00Z"), ZoneOffset.UTC);
        IdempotencyGuard guard = new IdempotencyGuard(new InMemoryIdempotencyStore(), fixed);

        guard.execute("u1", "H-07", "idem-key-002", "{\"amount\":350.00}", () -> "PAY001");

        assertThatThrownBy(() -> guard.execute("u1", "H-07", "idem-key-002", "{\"amount\":400.00}", () -> "PAY002"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
    }
}
