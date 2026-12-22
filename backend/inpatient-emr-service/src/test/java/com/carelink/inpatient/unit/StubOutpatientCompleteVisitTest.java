package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StubOutpatientCompleteVisitTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 22);

    @Test
    void completeVisitReleasesSlotAndSupportsIdempotentReplay() {
        StubOutpatientPort port = new StubOutpatientPort();
        port.resetQueueForDate(TODAY);
        port.checkIn("60001", "3001", "chk-1");
        port.checkIn("60002", "3001", "chk-2");
        OutpatientPort.OutpatientCallView called = port.callNext("3001", TODAY, "next-1");
        assertThat(called.registrationId()).isEqualTo("60001");
        assertThat(called.status()).isEqualTo("IN_PROGRESS");

        OutpatientPort.OutpatientCallView completed = port.completeVisit("60001", "3001");
        assertThat(completed.status()).isEqualTo("VISITED");
        assertThat(port.getCallQueue("3001", TODAY).currentCall()).isNull();
        assertThat(port.getCallQueue("3001", TODAY).waiting())
                .extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60002");

        // 重复完成幂等返回，不改变状态
        OutpatientPort.OutpatientCallView replay = port.completeVisit("60001", "3001");
        assertThat(replay.status()).isEqualTo("VISITED");

        // 释放诊位后可顺畅呼叫下一位
        OutpatientPort.OutpatientCallView second = port.callNext("3001", TODAY, "next-2");
        assertThat(second.registrationId()).isEqualTo("60002");
        assertThat(second.status()).isEqualTo("IN_PROGRESS");
    }

    @Test
    void completeVisitRejectsInvalidStateOwnershipAndMissingRegistration() {
        StubOutpatientPort port = new StubOutpatientPort();
        port.resetQueueForDate(TODAY);
        port.checkIn("60001", "3001", "chk-1");
        port.checkIn("60002", "3001", "chk-2");

        assertThatThrownBy(() -> port.completeVisit("  ", "3001"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.completeVisit("NO-SUCH", "3001"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);

        // CHECKED_IN 尚未叫号，不能直接完成
        assertThatThrownBy(() -> port.completeVisit("60002", "3001"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        // RESERVED / SKIPPED 均不可完成
        assertThatThrownBy(() -> port.completeVisit("60003", "3002"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        port.skipPatient("60002", "3001", "离开", "skip-1");
        assertThatThrownBy(() -> port.completeVisit("60002", "3001"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        port.callNext("3001", TODAY, "next-1");
        assertThatThrownBy(() -> port.completeVisit("60001", "3002"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        // doctorId 为空时跳过医生归属校验
        assertThat(port.completeVisit("60001", null).status()).isEqualTo("VISITED");
    }
}
