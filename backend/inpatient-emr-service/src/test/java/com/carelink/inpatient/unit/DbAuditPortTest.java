package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.common.AuditRecorder;
import com.carelink.inpatient.application.port.AuditPort;
import com.carelink.inpatient.infrastructure.persistence.DbAuditPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AuditLogEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AuditLogMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P2 AuditPort 落库：DbAuditPort 写 audit_log、字段缺失丢弃、落库失败不抛；
 * AuditRecorder 补操作者/追踪号/时间且失败不阻断、noop 不调用端口。
 */
class DbAuditPortTest {

    private static AuditPort.AuditEvent event() {
        return new AuditPort.AuditEvent("U-1001", "ADMISSION_ACCEPT", "ENCOUNTER", "E-10001",
                "tr-audit-01", OffsetDateTime.of(2026, 12, 27, 4, 0, 0, 0, ZoneOffset.UTC));
    }

    @Test
    void logPersistsAuditRow() {
        AuditLogMapper mapper = mock(AuditLogMapper.class);
        new DbAuditPort(mapper).log(event());

        ArgumentCaptor<AuditLogEntity> captor = ArgumentCaptor.forClass(AuditLogEntity.class);
        verify(mapper).insert(captor.capture());
        AuditLogEntity saved = captor.getValue();
        assertThat(saved.getActorId()).isEqualTo("U-1001");
        assertThat(saved.getAction()).isEqualTo("ADMISSION_ACCEPT");
        assertThat(saved.getBizType()).isEqualTo("ENCOUNTER");
        assertThat(saved.getBizId()).isEqualTo("E-10001");
        assertThat(saved.getTraceId()).isEqualTo("tr-audit-01");
        assertThat(saved.getOccurredAt()).isEqualTo(
                java.time.LocalDateTime.of(2026, 12, 27, 4, 0, 0));
    }

    @Test
    void logDropsIncompleteEventWithoutThrowing() {
        AuditLogMapper mapper = mock(AuditLogMapper.class);
        DbAuditPort port = new DbAuditPort(mapper);

        assertThatCode(() -> port.log(null)).doesNotThrowAnyException();
        assertThatCode(() -> port.log(new AuditPort.AuditEvent(
                " ", "ADMISSION_ACCEPT", "ENCOUNTER", "E-1", "tr-1", OffsetDateTime.now(ZoneOffset.UTC))))
                .doesNotThrowAnyException();
        assertThatCode(() -> port.log(new AuditPort.AuditEvent(
                "U-1", "ADMISSION_ACCEPT", "ENCOUNTER", null, "tr-1", OffsetDateTime.now(ZoneOffset.UTC))))
                .doesNotThrowAnyException();
        verify(mapper, never()).insert(any(AuditLogEntity.class));
    }

    @Test
    void logSwallowsPersistenceFailure() {
        AuditLogMapper mapper = mock(AuditLogMapper.class);
        when(mapper.insert(any(AuditLogEntity.class))).thenThrow(new RuntimeException("模拟审计表不可用"));

        assertThatCode(() -> new DbAuditPort(mapper).log(event())).doesNotThrowAnyException();
    }

    @Test
    void recorderFillsActorTraceAndTimeAndSwallowsPortFailure() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T04:00:00Z"), ZoneOffset.UTC);
        AuditPort failing = e -> {
            throw new RuntimeException("模拟审计端口失败");
        };
        AuditRecorder recorder = new AuditRecorder(failing, clock);

        // 无登录上下文操作者记 SYSTEM；端口抛异常也不阻断主流程。
        assertThatCode(() -> recorder.record("ORDER_SUBMIT", "ORDER", 42L))
                .doesNotThrowAnyException();

        java.util.List<AuditPort.AuditEvent> events = new java.util.ArrayList<>();
        new AuditRecorder(events::add, clock).record("EMR_SIGN", "EMR_RECORD", "R-9");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).actorId()).isEqualTo("SYSTEM");
        assertThat(events.get(0).action()).isEqualTo("EMR_SIGN");
        assertThat(events.get(0).bizType()).isEqualTo("EMR_RECORD");
        assertThat(events.get(0).bizId()).isEqualTo("R-9");
        assertThat(events.get(0).traceId()).isNotBlank();
        assertThat(events.get(0).occurredAt()).isEqualTo(
                OffsetDateTime.of(2026, 12, 27, 4, 0, 0, 0, ZoneOffset.UTC));
    }

    @Test
    void noopRecorderAndBlankBizIdSkipPort() {
        assertThatCode(() -> AuditRecorder.noop().record("CHARGE_SUBMIT", "ENCOUNTER", 1L))
                .doesNotThrowAnyException();

        java.util.List<AuditPort.AuditEvent> events = new java.util.ArrayList<>();
        AuditRecorder recorder = new AuditRecorder(events::add, Clock.systemUTC());
        recorder.record("CHARGE_SUBMIT", "ENCOUNTER", null);
        recorder.record("CHARGE_SUBMIT", "ENCOUNTER", "  ");
        assertThat(events).isEmpty();
    }
}
