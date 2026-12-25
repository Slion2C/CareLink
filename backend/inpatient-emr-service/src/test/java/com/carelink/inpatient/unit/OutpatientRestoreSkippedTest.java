package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** N-07 过号恢复：SKIPPED 回候诊队尾，恢复后可叫号；非过号/跨医生拒绝。 */
class OutpatientRestoreSkippedTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 25);

    @Test
    void restoreSkippedReturnsToQueueTailAndCanBeCalledAgain() {
        StubOutpatientPort port = new StubOutpatientPort();
        port.seedLocalDemoQueue(TODAY);
        // 60001(#1) 叫号后过号；候诊还有 60002(#2)、60004(#3)
        port.callNext("3001", TODAY, "next-1");
        OutpatientPort.OutpatientCallView skipped = port.skipPatient("60001", "3001", "未到诊室", "skip-1");
        assertThat(skipped.status()).isEqualTo("SKIPPED");

        // 过号患者在队列 skipped 列表可见（刷新不消失），不在 waiting
        OutpatientPort.OutpatientCallQueueView queue = port.getCallQueue("3001", TODAY);
        assertThat(queue.waiting())
                .extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60002", "60004");
        assertThat(queue.skipped())
                .extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60001");

        // 恢复：回候诊队尾，新号 = 当日最大号(60005 的 #4) + 1 = 5，清过号原因
        OutpatientPort.OutpatientCallView restored = port.restoreSkipped("60001", "3001", "restore-1");
        assertThat(restored.status()).isEqualTo("CHECKED_IN");
        assertThat(restored.queueNo()).isEqualTo(5);
        assertThat(restored.skipReason()).isNull();
        assertThat(restored.callCount()).isZero();

        OutpatientPort.OutpatientCallQueueView after = port.getCallQueue("3001", TODAY);
        assertThat(after.skipped()).isEmpty();
        assertThat(after.waiting())
                .extracting(OutpatientPort.OutpatientCallView::registrationId)
                .containsExactly("60002", "60004", "60001");

        // 恢复后可指定叫号（重呼路径）
        OutpatientPort.OutpatientCallView recalled = port.callPatient("60001", "3001", "call-again-1");
        assertThat(recalled.status()).isEqualTo("IN_PROGRESS");
        assertThat(recalled.callCount()).isEqualTo(1);
    }

    @Test
    void restoreSkippedRejectsNonSkippedAndOtherDoctor() {
        StubOutpatientPort port = new StubOutpatientPort();
        port.seedLocalDemoQueue(TODAY);

        // 已签到未过号不可恢复
        assertThatThrownBy(() -> port.restoreSkipped("60002", "3001", "restore-x"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageNotContaining("CHECKED_IN");

        port.skipPatient("60002", "3001", "过号", "skip-2");
        // 跨医生不可恢复
        assertThatThrownBy(() -> port.restoreSkipped("60002", "3002", "restore-y"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        // 不存在挂号
        assertThatThrownBy(() -> port.restoreSkipped("NO-SUCH", "3001", "restore-z"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
    }
}
