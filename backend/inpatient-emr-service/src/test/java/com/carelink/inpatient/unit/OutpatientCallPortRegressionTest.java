package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutpatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class OutpatientCallPortRegressionTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 21);

    @Test
    void legacyRegistrationStubBehaviorRemainsIntact() {
        StubOutpatientPort port = new StubOutpatientPort();
        assertThat(port.getRegistrationSummary("REG-10001", "P-10001").doctorId()).isEqualTo("DOC-01");
        assertThat(port.getRegistrationSummary("50099", "10001").status()).isEqualTo("CANCELLED");
        assertThat(port.isVisitValid("50005", "10005", TODAY).valid()).isTrue();
        assertThatThrownBy(() -> port.getRegistrationSummary("50099", "10002"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> port.getRegistrationSummary("NO-SUCH", "10001"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
    }

    @Test
    void defaultQueueSupportsCheckInSummaryAndVisitValidity() {
        StubOutpatientPort port = new StubOutpatientPort();
        port.resetQueueForDate(TODAY);
        OutpatientPort.OutpatientCheckInView first = port.checkIn("60001", "3001", "chk-1");
        assertThat(first.status()).isEqualTo("CHECKED_IN");
        assertThat(first.queueNo()).isEqualTo(1);
        assertThat(first.checkedInAt()).isNotNull();
        OutpatientPort.OutpatientCheckInView replay = port.checkIn("60001", "3001", "chk-2");
        assertThat(replay.checkedInAt()).isEqualTo(first.checkedInAt());

        assertThat(port.isVisitValid("60001", "10001", TODAY).valid()).isTrue();
        assertThat(port.isVisitValid("60001", "10001", TODAY.plusDays(1)).valid()).isFalse();
        assertThat(port.getRegistrationSummary("60001", "10001").patientId()).isEqualTo("10001");
        assertThat(port.getRegistrationSummary("60003", "10005").doctorId()).isEqualTo("3002");

        assertThatThrownBy(() -> port.checkIn("60002", "3002", "chk-cross"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> port.checkIn("NO-SUCH", "3001", "chk-404"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
    }

    @Test
    void queueCallNextCallPatientAndSkipRespectStateMachine() {
        StubOutpatientPort port = new StubOutpatientPort();
        port.resetQueueForDate(TODAY);
        port.checkIn("60001", "3001", "chk-1");
        port.checkIn("60002", "3001", "chk-2");

        OutpatientPort.OutpatientCallQueueView queue = port.getCallQueue("3001", TODAY);
        assertThat(queue.currentCall()).isNull();
        assertThat(queue.waiting()).extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60001", "60002");

        OutpatientPort.OutpatientCallView called = port.callNext("3001", TODAY, "next-1");
        assertThat(called.registrationId()).isEqualTo("60001");
        assertThat(called.status()).isEqualTo("IN_PROGRESS");
        assertThat(called.callCount()).isEqualTo(1);
        assertThat(called.calledBy()).isEqualTo("3001");
        assertThatThrownBy(() -> port.callNext("3001", TODAY, "next-while-current"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        OutpatientPort.OutpatientCallView recalled = port.callPatient("60001", "3001", "call-1");
        assertThat(recalled.callCount()).isEqualTo(2);
        assertThatThrownBy(() -> port.callPatient("60001", "3002", "call-cross"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> port.callPatient("60003", "3002", "call-reserved"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        assertThatThrownBy(() -> port.skipPatient("60003", "3002", "未签到", "skip-reserved"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        OutpatientPort.OutpatientCallView skipped = port.skipPatient("60001", "3001", " 过号 ", "skip-1");
        assertThat(skipped.status()).isEqualTo("SKIPPED");
        assertThat(skipped.skipReason()).isEqualTo("过号");
        OutpatientPort.OutpatientCallView second = port.callNext("3001", TODAY, "next-2");
        assertThat(second.registrationId()).isEqualTo("60002");
        assertThat(second.callCount()).isEqualTo(1);
        port.skipPatient("60002", "3001", "离开", "skip-2");
        assertThat(port.callNext("3001", TODAY, "next-empty")).isNull();
        assertThat(port.getCallQueue("3001", TODAY).waiting()).isEmpty();
        assertThat(port.getCallQueue("3001", TODAY).currentCall()).isNull();
    }

    @Test
    void callPatientRejectsSecondInProgressAndConcurrentCallNextHasSingleWinner() throws Exception {
        StubOutpatientPort port = new StubOutpatientPort();
        port.resetQueueForDate(TODAY);
        port.checkIn("60001", "3001", "chk-1");
        port.checkIn("60002", "3001", "chk-2");
        port.callNext("3001", TODAY, "next-60001");
        assertThatThrownBy(() -> port.callPatient("60002", "3001", "call-second"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        OutpatientPort.OutpatientCallQueueView queue = port.getCallQueue("3001", TODAY);
        assertThat(queue.currentCall().registrationId()).isEqualTo("60001");
        assertThat(queue.waiting()).extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60002");

        StubOutpatientPort concurrent = new StubOutpatientPort();
        concurrent.resetQueueForDate(TODAY);
        concurrent.checkIn("60001", "3001", "c-chk-1");
        concurrent.checkIn("60002", "3001", "c-chk-2");
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        int successes = 0;
        int conflicts = 0;
        try {
            java.util.List<java.util.concurrent.Future<OutpatientPort.OutpatientCallView>> futures =
                    new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return concurrent.callNext("3001", TODAY, "c-next-" + index);
                }));
            }
            for (java.util.concurrent.Future<OutpatientPort.OutpatientCallView> future : futures) {
                try {
                    assertThat(future.get().status()).isEqualTo("IN_PROGRESS");
                    successes++;
                } catch (java.util.concurrent.ExecutionException ex) {
                    assertThat(ex.getCause()).isInstanceOf(DomainExceptions.StateConflictException.class);
                    conflicts++;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(successes).isEqualTo(1);
        assertThat(conflicts).isEqualTo(1);
        OutpatientPort.OutpatientCallQueueView after = concurrent.getCallQueue("3001", TODAY);
        assertThat(after.currentCall()).isNotNull();
        assertThat(after.waiting()).hasSize(1);
    }

    @Test
    void jointQueueDegradesToLocalStateMachineWhenYuSyncUnavailable() {
        // Feign mock 默认返回 null：R035/R020/R024 同步全部失败，应降级本地队列而非抛「尚未开放」。
        JointOutpatientAdapter adapter = new JointOutpatientAdapter(mock(RegistrationInternalFeignClient.class));
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));

        OutpatientPort.OutpatientCheckInView checkedIn = adapter.checkIn("60001", "3001", "k1");
        assertThat(checkedIn.status()).isEqualTo("CHECKED_IN");
        assertThat(checkedIn.checkedInAt()).isNotNull();
        // 签到幂等
        assertThat(adapter.checkIn("60001", "3001", "k1-replay").checkedInAt())
                .isEqualTo(checkedIn.checkedInAt());
        adapter.checkIn("60002", "3001", "k2");

        OutpatientPort.OutpatientCallQueueView queue = adapter.getCallQueue("3001", today);
        assertThat(queue.currentCall()).isNull();
        assertThat(queue.waiting()).extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60001", "60002");

        OutpatientPort.OutpatientCallView called = adapter.callNext("3001", today, "next-1");
        assertThat(called.registrationId()).isEqualTo("60001");
        assertThat(called.status()).isEqualTo("IN_PROGRESS");
        assertThat(called.callCount()).isEqualTo(1);
        assertThatThrownBy(() -> adapter.callNext("3001", today, "next-conflict"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        assertThatThrownBy(() -> adapter.callPatient("60002", "3001", "call-second"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        // 重呼 callCount+1
        assertThat(adapter.callPatient("60001", "3001", "recall-1").callCount()).isEqualTo(2);

        // 完成就诊释放叫号位（R021 同步失败降级本地 VISITED），重复完成幂等
        assertThat(adapter.completeVisit("60001", "3001").status()).isEqualTo("VISITED");
        assertThat(adapter.completeVisit("60001", "3001").status()).isEqualTo("VISITED");

        OutpatientPort.OutpatientCallView second = adapter.callNext("3001", today, "next-2");
        assertThat(second.registrationId()).isEqualTo("60002");
        assertThat(adapter.skipPatient("60002", "3001", "过号", "skip-1").status()).isEqualTo("SKIPPED");
        assertThat(adapter.callNext("3001", today, "next-empty")).isNull();
        assertThat(adapter.getCallQueue("3001", today).waiting()).isEmpty();

        // 按患者查今日挂号：R024 失败降级 null
        assertThat(adapter.findTodayRegistrationByPatient("10001")).isNull();
    }

    @Test
    void jointQueueSeedsFromR024AndSyncsCheckInAndVisitComplete() {
        RegistrationInternalFeignClient feign = mock(RegistrationInternalFeignClient.class);
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var order1 = new RegistrationInternalFeignClient.RegistrationOrderView(
                "60001", "10001", "3001", "1001", null, today, "09:00", "09:15", 2,
                "RESERVED", null, null, null, null);
        var order2 = new RegistrationInternalFeignClient.RegistrationOrderView(
                "60002", "10002", "3001", "1001", null, today, "09:15", "09:30", 1,
                "CHECKED_IN", java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC), null, null, null);
        org.mockito.Mockito.when(feign.orders(
                        org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("3001"),
                        org.mockito.ArgumentMatchers.eq(today), org.mockito.ArgumentMatchers.eq(today),
                        org.mockito.ArgumentMatchers.eq(today), org.mockito.ArgumentMatchers.isNull(),
                        org.mockito.ArgumentMatchers.eq(1), org.mockito.ArgumentMatchers.eq(100)))
                .thenReturn(new com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope<>(
                        200, "成功",
                        new RegistrationInternalFeignClient.RegistrationOrderPage(List.of(order1, order2), 1, 100, 2L),
                        "tr-1", null));
        org.mockito.Mockito.when(feign.summary("60001", "10001"))
                .thenReturn(new com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope<>(
                        200, "成功",
                        new OutpatientPort.RegistrationSummary("60001", "10001", "3001", "1001", today, "09:00", "09:15", "RESERVED"),
                        "tr-2", null));
        var checkedInOrder = new RegistrationInternalFeignClient.RegistrationOrderView(
                "60001", "10001", "3001", "1001", null, today, "09:00", "09:15", 2,
                "CHECKED_IN", java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC), null, null, null);
        org.mockito.Mockito.when(feign.checkInOrder(
                        org.mockito.ArgumentMatchers.eq("60001"),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope<>(
                        200, "成功", checkedInOrder, "tr-3", null));
        var visitedOrder = new RegistrationInternalFeignClient.RegistrationOrderView(
                "60002", "10002", "3001", "1001", null, today, "09:15", "09:30", 1,
                "VISITED", null, null, java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC), null);
        org.mockito.Mockito.when(feign.visitCompleteOrder(
                        org.mockito.ArgumentMatchers.eq("60002"),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope<>(
                        200, "成功", visitedOrder, "tr-4", null));

        JointOutpatientAdapter adapter = new JointOutpatientAdapter(feign);
        // R024 种子：60002 已签到进候诊，60001 未签到不进候诊
        OutpatientPort.OutpatientCallQueueView queue = adapter.getCallQueue("3001", today);
        assertThat(queue.waiting()).extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60002");

        // 签到同步 R020 并回填 queueNo
        OutpatientPort.OutpatientCheckInView checkedIn = adapter.checkIn("60001", "3001", "chk-60001");
        assertThat(checkedIn.status()).isEqualTo("CHECKED_IN");
        assertThat(checkedIn.queueNo()).isEqualTo(2);
        assertThat(checkedIn.patientId()).isEqualTo("10001");
        org.mockito.Mockito.verify(feign).checkInOrder(
                org.mockito.ArgumentMatchers.eq("60001"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());

        // 队列按 queueNo 升序：60002(1) 在 60001(2) 前
        assertThat(adapter.getCallQueue("3001", today).waiting())
                .extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60002", "60001");

        OutpatientPort.OutpatientCallView called = adapter.callNext("3001", today, "next-1");
        assertThat(called.registrationId()).isEqualTo("60002");
        assertThat(adapter.completeVisit("60002", "3001").status()).isEqualTo("VISITED");
        org.mockito.Mockito.verify(feign).visitCompleteOrder(
                org.mockito.ArgumentMatchers.eq("60002"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());
        // 已同步的重复完成不重复调 R021
        adapter.completeVisit("60002", "3001");
        org.mockito.Mockito.verify(feign, org.mockito.Mockito.times(1)).visitCompleteOrder(
                org.mockito.ArgumentMatchers.eq("60002"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void jointFindTodayRegistrationByPatientUsesR024() {
        RegistrationInternalFeignClient feign = mock(RegistrationInternalFeignClient.class);
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var cancelled = new RegistrationInternalFeignClient.RegistrationOrderView(
                "60009", "10001", "3001", "1001", null, today, "08:00", "08:15", 1,
                "CANCELLED", null, null, null, null);
        var reserved = new RegistrationInternalFeignClient.RegistrationOrderView(
                "60010", "10001", "3001", "1001", null, today, "10:00", "10:15", 5,
                "RESERVED", null, null, null, null);
        org.mockito.Mockito.when(feign.orders(
                        org.mockito.ArgumentMatchers.eq("10001"), org.mockito.ArgumentMatchers.isNull(),
                        org.mockito.ArgumentMatchers.eq(today), org.mockito.ArgumentMatchers.eq(today),
                        org.mockito.ArgumentMatchers.eq(today), org.mockito.ArgumentMatchers.isNull(),
                        org.mockito.ArgumentMatchers.eq(1), org.mockito.ArgumentMatchers.eq(100)))
                .thenReturn(new com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope<>(
                        200, "成功",
                        new RegistrationInternalFeignClient.RegistrationOrderPage(List.of(cancelled, reserved), 1, 100, 2L),
                        "tr-1", null));

        JointOutpatientAdapter adapter = new JointOutpatientAdapter(feign);
        OutpatientPort.RegistrationSummary summary = adapter.findTodayRegistrationByPatient("10001");
        assertThat(summary).isNotNull();
        assertThat(summary.registrationId()).isEqualTo("60010");
        assertThat(summary.status()).isEqualTo("RESERVED");
        assertThat(summary.visitDate()).isEqualTo(today);
        assertThat(adapter.findTodayRegistrationByPatient("  ")).isNull();
    }
}
