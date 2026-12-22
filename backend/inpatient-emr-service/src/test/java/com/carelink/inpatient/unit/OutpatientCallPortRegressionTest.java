package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutpatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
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
    void jointOutpatientQueueMethodsFailClosedAsExternalUnavailable() {
        JointOutpatientAdapter adapter = new JointOutpatientAdapter(mock(RegistrationInternalFeignClient.class));
        List<Runnable> calls = List.of(
                () -> adapter.checkIn("60001", "3001", "k1"),
                () -> adapter.getCallQueue("3001", TODAY),
                () -> adapter.callNext("3001", TODAY, "k2"),
                () -> adapter.callPatient("60001", "3001", "k3"),
                () -> adapter.skipPatient("60001", "3001", "过号", "k4")
        );
        for (Runnable call : calls) {
            assertThatThrownBy(call::run)
                    .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        }
    }
}
