package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.joint.JointOutpatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.application.port.OutpatientPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** N-06 completeVisit 触发 R021 + 叫号队列落库重启恢复。 */
class JointQueuePersistenceAndCompleteTest {

    private static final LocalDate TODAY = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    private JdbcTemplate jdbc;
    private RegistrationInternalFeignClient registration;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:queue" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE outpatient_call_queue (
                  registration_id VARCHAR(64) NOT NULL, patient_id VARCHAR(64),
                  doctor_id VARCHAR(64) NOT NULL, department_id VARCHAR(64),
                  visit_date DATE NOT NULL, queue_no INT, status VARCHAR(32) NOT NULL,
                  checked_in_at DATETIME(3), called_at DATETIME(3), called_by VARCHAR(64),
                  call_count INT NOT NULL DEFAULT 0, skip_reason VARCHAR(255),
                  check_in_synced TINYINT NOT NULL DEFAULT 0,
                  complete_synced TINYINT NOT NULL DEFAULT 0, arrived_at DATETIME(3),
                  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  PRIMARY KEY (registration_id))""");
        registration = mock(RegistrationInternalFeignClient.class);
        when(registration.summary(anyString(), anyString())).thenAnswer(inv -> {
            String regId = inv.getArgument(0);
            return new RemoteEnvelope<>(200, "ok",
                    new OutpatientPort.RegistrationSummary(regId, inv.getArgument(1), "3001", "10",
                            TODAY, null, null, "RESERVED"),
                    "t", "2026-12-24T00:00:00Z");
        });
        // R024 按医生今日订单供 ensureEntry 解析 patientId（摘要必传）
        when(registration.orders(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new RemoteEnvelope<>(200, "ok",
                        new RegistrationInternalFeignClient.RegistrationOrderPage(List.of(
                                new RegistrationInternalFeignClient.RegistrationOrderView(
                                        "60001", "100060001", "3001", "10", null, TODAY,
                                        null, null, 1, "RESERVED", null, null, null, null),
                                new RegistrationInternalFeignClient.RegistrationOrderView(
                                        "60002", "100060002", "3001", "10", null, TODAY,
                                        null, null, 2, "RESERVED", null, null, null, null)),
                        1, 100, 2L), "t", "2026-12-24T00:00:00Z"));
        when(registration.checkInOrder(anyString(), anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("R020 同步失败降级"));
    }

    @Test
    void queueSurvivesRestartWithCallProgress() {
        JointOutpatientAdapter first = new JointOutpatientAdapter(registration, jdbc);
        first.checkIn("60001", "3001", "k-check-1");
        first.checkIn("60002", "3001", "k-check-2");
        OutpatientPort.OutpatientCallView called = first.callNext("3001", TODAY, "k-call-1");
        assertThat(called.registrationId()).isEqualTo("60001");
        first.callPatient("60001", "3001", "k-recall-1"); // 重呼 callCount=2
        first.skipPatient("60002", "3001", "过号", "k-skip-1");

        // 模拟重启：新实例（空内存）+ 同一数据库，R024 仍不可用
        JointOutpatientAdapter restarted = new JointOutpatientAdapter(registration, jdbc);
        OutpatientPort.OutpatientCallQueueView queue = restarted.getCallQueue("3001", TODAY);
        assertThat(queue.currentCall()).isNotNull();
        assertThat(queue.currentCall().registrationId()).isEqualTo("60001");
        assertThat(queue.currentCall().status()).isEqualTo("IN_PROGRESS");
        assertThat(queue.currentCall().callCount()).isEqualTo(2);
        assertThat(queue.waiting()).isEmpty(); // 60002 已过号，不在候诊

        // 过号状态也恢复：不可再叫号
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> restarted.callPatient("60002", "3001", "k-call-2"))
                .isInstanceOf(com.carelink.inpatient.domain.exception.DomainExceptions.StateConflictException.class);
    }

    @Test
    void completeVisitSyncsR021AndIsIdempotent() {
        when(registration.visitCompleteOrder(anyString(), anyString(), anyString(), any()))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new RegistrationInternalFeignClient.RegistrationOrderView(
                                "60001", "100060001", "3001", "10", null, TODAY, null, null,
                                1, "VISITED", null, null, null, null),
                        "t", "2026-12-24T00:00:00Z"));
        JointOutpatientAdapter adapter = new JointOutpatientAdapter(registration, jdbc);
        adapter.checkIn("60001", "3001", "k-check-1");
        adapter.callNext("3001", TODAY, "k-call-1");

        OutpatientPort.OutpatientCallView done = adapter.completeVisit("60001", "3001", "k-complete-1");
        assertThat(done.status()).isEqualTo("VISITED");
        verify(registration, times(1)).visitCompleteOrder(anyString(), anyString(), anyString(), any());

        // 幂等重放：已 VISITED 且已同步，不再调 R021
        OutpatientPort.OutpatientCallView replay = adapter.completeVisit("60001", "3001", "k-complete-1");
        assertThat(replay.status()).isEqualTo("VISITED");
        verify(registration, times(1)).visitCompleteOrder(anyString(), anyString(), anyString(), any());

        // 叫号位已释放，可叫下一位
        adapter.checkIn("60002", "3001", "k-check-2");
        assertThat(adapter.callNext("3001", TODAY, "k-call-2").registrationId()).isEqualTo("60002");
    }

    @Test
    void completeVisitDegradesWhenR021FailsAndRetriesOnReplay() {
        when(registration.visitCompleteOrder(anyString(), anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("R021 不可用"))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new RegistrationInternalFeignClient.RegistrationOrderView(
                                "60001", "100060001", "3001", "10", null, TODAY, null, null,
                                1, "VISITED", null, null, null, null),
                        "t", "2026-12-24T00:00:00Z"));
        JointOutpatientAdapter adapter = new JointOutpatientAdapter(registration, jdbc);
        adapter.checkIn("60001", "3001", "k-check-1");
        adapter.callNext("3001", TODAY, "k-call-1");

        // R021 失败降级本地 VISITED，不抛错
        assertThat(adapter.completeVisit("60001", "3001", "k-complete-1").status()).isEqualTo("VISITED");
        // 重放重试未成功的同步
        assertThat(adapter.completeVisit("60001", "3001", "k-complete-1").status()).isEqualTo("VISITED");
        verify(registration, times(2)).visitCompleteOrder(anyString(), anyString(), anyString(), any());
    }

    @Test
    void confirmArrivalPersistsAndSurvivesRelogin() {
        JointOutpatientAdapter first = new JointOutpatientAdapter(registration, jdbc);
        first.checkIn("60001", "3001", "k-check-arr");
        first.callNext("3001", TODAY, "k-call-arr");
        OutpatientPort.OutpatientCallView arrived = first.confirmArrival("60001", "3001", "k-arr-1");
        assertThat(arrived.arrivedAt()).isNotNull();
        // 重复确认幂等保留首次到诊时刻
        assertThat(first.confirmArrival("60001", "3001", "k-arr-2").arrivedAt())
                .isEqualTo(arrived.arrivedAt());

        // 模拟重登录/重启：新实例经队列恢复当前叫号与到诊状态
        JointOutpatientAdapter restarted = new JointOutpatientAdapter(registration, jdbc);
        OutpatientPort.OutpatientCallQueueView queue = restarted.getCallQueue("3001", TODAY);
        assertThat(queue.currentCall()).isNotNull();
        assertThat(queue.currentCall().registrationId()).isEqualTo("60001");
        assertThat(queue.currentCall().arrivedAt()).isEqualTo(arrived.arrivedAt());
    }
}
