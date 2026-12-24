package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiExamAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiExamPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class LiExamPortRegressionTest {

    private static LiExamPort.ExamExecutionPushRequest pushRequest(String payStatus) {
        return new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO20261221001", "60001", "10001", "3001", "PAY-1", payStatus,
                List.of(new LiExamPort.ExamExecutionItem(
                        "701", "21", "INSPECTION", "排查感染", "血常规",
                        new BigDecimal("25.00"), BigDecimal.ONE))
        );
    }

    @Test
    void technologyCatalogSupportsFiltersPaginationAndClosedErrors() {
        StubLiExamPort port = new StubLiExamPort();
        LiExamPort.PortPage<LiExamPort.MedicalTechItem> page =
                port.listMedicalTechnologies("CHECK", null, true, 1, 1);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).techType()).isEqualTo("CHECK");
        assertThat(page.items().get(0).enabled()).isTrue();

        LiExamPort.PortPage<LiExamPort.MedicalTechItem> disabled =
                port.listMedicalTechnologies(null, "停用", false, 1, 20);
        assertThat(disabled.items()).extracting(LiExamPort.MedicalTechItem::medicalTechnologyId)
                .containsExactly("99");
        assertThat(port.getMedicalTechnology("21").techType()).isEqualTo("INSPECTION");
        assertThatThrownBy(() -> port.getMedicalTechnology("999"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThatThrownBy(() -> port.getMedicalTechnology("40404"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThatThrownBy(() -> port.listMedicalTechnologies(null, null, null, 0, 20))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void pushRequiresPaidAndReplaysThreadSafelyByKey() {
        StubLiExamPort port = new StubLiExamPort();
        assertThatThrownBy(() -> port.pushExamExecution(pushRequest("PENDING_PAYMENT"), "push-unpaid"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        assertThatThrownBy(() -> port.pushExamExecution(pushRequest("PAID"), ""))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        LiExamPort.ExamExecutionPushRequest paid = pushRequest("PAID");
        LiExamPort.ExamExecutionPushResult first = port.pushExamExecution(paid, "push-paid");
        LiExamPort.ExamExecutionPushResult replay = port.pushExamExecution(pushRequest("PAID"), "push-paid");
        assertThat(first.acceptedRequestIds()).containsExactly("701");
        assertThat(replay.acceptedRequestIds()).containsExactly("701");

        LiExamPort.ExamExecutionPushRequest changed = new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO20261221001", "60001", "10001", "3001", "PAY-1", "PAID",
                List.of(new LiExamPort.ExamExecutionItem(
                        "701", "21", "INSPECTION", "排查感染", "血常规",
                        new BigDecimal("99.00"), BigDecimal.ONE))
        );
        assertThatThrownBy(() -> port.pushExamExecution(changed, "push-paid"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
    }

    @Test
    void resultPendingCompletedCancelRejectAndAdviceDegradation() {
        StubLiExamPort port = new StubLiExamPort();
        port.pushExamExecution(pushRequest("PAID"), "push-1");
        LiExamPort.LiExamRequestResult pending = port.getExamRequestResult("701");
        assertThat(pending.pending()).isTrue();
        assertThat(pending.examResult()).isNull();

        port.markExamExecuting("7001");
        assertThatThrownBy(() -> port.cancelExamExecution("7001", List.of("701"), "取消", "cancel-started"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        OffsetDateTime finish = OffsetDateTime.of(2026, 12, 21, 10, 0, 0, 0, ZoneOffset.UTC);
        port.markExamCompleted("701", "白细胞升高", "FILE-701", finish);
        LiExamPort.LiExamRequestResult done = port.getExamRequestResult("701");
        assertThat(done.pending()).isFalse();
        assertThat(done.examState()).isEqualTo("DONE");
        assertThat(done.examResult()).isEqualTo("白细胞升高");
        assertThat(done.resultFileId()).isEqualTo("FILE-701");
        assertThat(done.finishTime()).isEqualTo(finish);

        StubLiExamPort completable = new StubLiExamPort();
        completable.pushExamExecution(pushRequest("PAID"), "push-cancel");
        LiExamPort.ExamExecutionCancelResult cancelled1 =
                completable.cancelExamExecution("7001", List.of("701"), "患者取消", "cancel-key");
        LiExamPort.ExamExecutionCancelResult cancelled2 =
                completable.cancelExamExecution("7001", List.of("701"), "再次撤销", "cancel-key-2");
        assertThat(cancelled1.cancelled()).isTrue();
        assertThat(cancelled1.stoppedRequestIds()).containsExactly("701");
        assertThat(cancelled1.status()).isEqualTo("STOPPED");
        assertThat(cancelled2.cancelled()).isTrue();
        assertThat(cancelled2.isCancelledFor(List.of("701"))).isTrue();
        assertThat(completable.getExamRequestResult("701").pending()).isFalse();

        StubLiExamPort rejected = new StubLiExamPort();
        rejected.pushExamExecution(pushRequest("PAID"), "push-reject");
        rejected.markCancelRejected("7001");
        assertThatThrownBy(() -> rejected.cancelExamExecution("7001", List.of("701"), "撤销", "cancel-reject"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        assertThat(port.getDiagnosisAdvice("7001").status()).isEqualTo("READY");
        port.markDiagnosisAdviceFailed("7001");
        LiExamPort.LiDiagnosisAdvice failed = port.getDiagnosisAdvice("7001");
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.diagnosisAdvice()).isNull();
    }

    @Test
    void pushIsIdempotentByExamRequestIdAndRejectsConflictsAndDuplicates() {
        StubLiExamPort port = new StubLiExamPort();
        LiExamPort.ExamExecutionPushRequest paid = pushRequest("PAID");
        LiExamPort.ExamExecutionPushResult first = port.pushExamExecution(paid, "k1");
        assertThat(first.examOrderId()).isEqualTo("7001");
        assertThat(first.acceptedRequestIds()).containsExactly("701");

        // 同 examRequestId 同内容不同幂等键：幂等放行
        LiExamPort.ExamExecutionPushResult sameContentNewKey = port.pushExamExecution(pushRequest("PAID"), "k2");
        assertThat(sameContentNewKey.examOrderId()).isEqualTo("7001");
        assertThat(sameContentNewKey.acceptedRequestIds()).containsExactly("701");

        // 同 examRequestId 换 examOrderId：50008，且原状态不被污染
        LiExamPort.ExamExecutionPushRequest changedOrder = new LiExamPort.ExamExecutionPushRequest(
                "7002", "EO20261221002", "60001", "10001", "3001", "PAY-1", "PAID",
                List.of(new LiExamPort.ExamExecutionItem(
                        "701", "21", "INSPECTION", "排查感染", "血常规",
                        new BigDecimal("25.00"), BigDecimal.ONE))
        );
        assertThatThrownBy(() -> port.pushExamExecution(changedOrder, "k3"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(port.getExamRequestResult("701").examOrderId()).isEqualTo("7001");

        // 同 examRequestId 改内容（金额/项目名）：50008
        LiExamPort.ExamExecutionPushRequest changedContent = new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO20261221001", "60001", "10001", "3001", "PAY-1", "PAID",
                List.of(new LiExamPort.ExamExecutionItem(
                        "701", "21", "INSPECTION", "排查感染", "静脉血常规",
                        new BigDecimal("26.00"), BigDecimal.ONE))
        );
        assertThatThrownBy(() -> port.pushExamExecution(changedContent, "k4"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(port.getExamRequestResult("701").examOrderId()).isEqualTo("7001");

        // 请求内重复 examRequestId：400，且不写入
        StubLiExamPort duplicatePort = new StubLiExamPort();
        LiExamPort.ExamExecutionItem item = new LiExamPort.ExamExecutionItem(
                "701", "21", "INSPECTION", "排查感染", "血常规", new BigDecimal("25.00"), BigDecimal.ONE);
        LiExamPort.ExamExecutionPushRequest duplicate = new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO20261221001", "60001", "10001", "3001", "PAY-1", "PAID",
                List.of(item, item));
        assertThatThrownBy(() -> duplicatePort.pushExamExecution(duplicate, "dup-key"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> duplicatePort.getExamRequestResult("701"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
    }

    @Test
    void concurrentPushSameRequestIsThreadSafe() throws Exception {
        StubLiExamPort port = new StubLiExamPort();
        int threads = 6;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(threads);
        try {
            List<java.util.concurrent.Future<LiExamPort.ExamExecutionPushResult>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return port.pushExamExecution(pushRequest("PAID"), "conc-key-" + index);
                }));
            }
            for (java.util.concurrent.Future<LiExamPort.ExamExecutionPushResult> future : futures) {
                LiExamPort.ExamExecutionPushResult result = future.get();
                assertThat(result.examOrderId()).isEqualTo("7001");
                assertThat(result.acceptedRequestIds()).containsExactly("701");
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(port.getExamRequestResult("701").examOrderId()).isEqualTo("7001");
        assertThat(port.getExamRequestResult("701").pending()).isTrue();
    }

    @Test
    void pushValidatesProjectCatalogAndLeavesNoDirtyState() {
        StubLiExamPort port = new StubLiExamPort();
        assertThatThrownBy(() -> port.pushExamExecution(requestWithItem(new LiExamPort.ExamExecutionItem(
                        "701", "40404", "CHECK", "排查", "未知项目", new BigDecimal("10.00"), BigDecimal.ONE)),
                "bad-404"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThatThrownBy(() -> port.pushExamExecution(requestWithItem(new LiExamPort.ExamExecutionItem(
                        "701", "99", "CHECK", "排查", "停用项目", new BigDecimal("10.00"), BigDecimal.ONE)),
                "bad-disabled"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.pushExamExecution(requestWithItem(new LiExamPort.ExamExecutionItem(
                        "701", "999", "CHECK", "排查", "故障项目", new BigDecimal("10.00"), BigDecimal.ONE)),
                "bad-999"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThatThrownBy(() -> port.pushExamExecution(requestWithItem(new LiExamPort.ExamExecutionItem(
                        "701", "21", "CHECK", "排查", "血常规", new BigDecimal("25.00"), BigDecimal.ONE)),
                "bad-type"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.getExamRequestResult("701"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        // 失败不占用幂等键：同一 key 后续合法请求可正常成功
        LiExamPort.ExamExecutionPushResult ok = port.pushExamExecution(pushRequest("PAID"), "bad-404");
        assertThat(ok.acceptedRequestIds()).containsExactly("701");
    }

    private static LiExamPort.ExamExecutionPushRequest requestWithItem(LiExamPort.ExamExecutionItem item) {
        return new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO20261221001", "60001", "10001", "3001", "PAY-1", "PAID", List.of(item));
    }

    @Test
    void reportsAndLisResultsOnlyReturnCompletedItemsAndAdviceListIsNeverNull() {
        StubLiExamPort port = new StubLiExamPort();
        LiExamPort.ExamExecutionPushRequest check = new LiExamPort.ExamExecutionPushRequest(
                "7002", "EO-7002", "60001", "10001", "3001", "PAY-2", "PAID",
                List.of(new LiExamPort.ExamExecutionItem(
                        "702", "35", "CHECK", "胸闷", "胸部CT",
                        new BigDecimal("260.00"), BigDecimal.ONE))
        );
        port.pushExamExecution(check, "push-check");
        assertThat(port.listExamReports("60001")).isEmpty();
        port.markExamCompleted("702", "未见明显异常", "FILE-702");
        assertThat(port.listExamReports("60001")).hasSize(1);
        assertThat(port.listLisResults("60001")).isEmpty();
        port.pushExamExecution(pushRequest("PAID"), "push-lab");
        port.markExamCompleted("701", "白细胞升高", "FILE-701");
        assertThat(port.listLisResults("60001")).hasSize(1);
        assertThatThrownBy(() -> port.getExamRequestResult("NO-SUCH"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
    }

    @Test
    void jointAdapterValidatesInputsAndFailClosedOnExternalErrors() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);

        assertThatThrownBy(() -> adapter.getMedicalTechnology(" "))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.pushExamExecution(pushRequest("PAID"), ""))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.pushExamExecution(null, "k"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        verify(li, never()).pushExamExecution(anyString(), any());

        doThrow(new RuntimeException("connect timeout")).when(li).getMedicalTechnology("21");
        assertThatThrownBy(() -> adapter.getMedicalTechnology("21"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        doReturn(new RemoteEnvelope<>(403, "forbidden", null, "t", "2026-12-21T00:00:00Z"))
                .when(li).getMedicalTechnology("35");
        assertThatThrownBy(() -> adapter.getMedicalTechnology("35"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        doReturn(new RemoteEnvelope<>(200, "ok", List.of(), "t", "2026-12-21T00:00:00Z"))
                .when(li).listExamReports("60001");
        assertThat(adapter.listExamReports("60001")).isEmpty();
        assertThatThrownBy(() -> adapter.listLisResults(" "))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void jointAdapterValidatesPushFieldsPayStatusItemsAndCatalogPagingBeforeRemoteCall() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);

        LiExamPort.ExamExecutionPushRequest valid = pushRequest("PAID");
        LiExamPort.ExamExecutionPushRequest missingOrderNo = new LiExamPort.ExamExecutionPushRequest(
                "7001", " ", "60001", "10001", "3001", "PAY-1", "PAID", valid.items());
        LiExamPort.ExamExecutionPushRequest emptyItems = new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO-1", "60001", "10001", "3001", "PAY-1", "PAID", List.of());
        LiExamPort.ExamExecutionItem item = valid.items().get(0);
        LiExamPort.ExamExecutionPushRequest duplicateItems = new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO-1", "60001", "10001", "3001", "PAY-1", "PAID", List.of(item, item));
        LiExamPort.ExamExecutionPushRequest invalidType = requestWithItem(new LiExamPort.ExamExecutionItem(
                "701", "21", "BAD", "排查", "血常规", new BigDecimal("25.00"), BigDecimal.ONE));
        LiExamPort.ExamExecutionPushRequest invalidQuantity = requestWithItem(new LiExamPort.ExamExecutionItem(
                "701", "21", "INSPECTION", "排查", "血常规", new BigDecimal("25.00"), BigDecimal.ZERO));
        LiExamPort.ExamExecutionPushRequest unpaid = pushRequest("PENDING_PAYMENT");

        for (LiExamPort.ExamExecutionPushRequest invalid : List.of(
                missingOrderNo, emptyItems, duplicateItems, invalidType, invalidQuantity)) {
            assertThatThrownBy(() -> adapter.pushExamExecution(invalid, "key-1"))
                    .isInstanceOf(DomainExceptions.ValidationException.class);
        }
        assertThatThrownBy(() -> adapter.pushExamExecution(unpaid, "key-1"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        assertThatThrownBy(() -> adapter.listMedicalTechnologies("BAD", null, null, 1, 20))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.listMedicalTechnologies("CHECK", null, null, 0, 20))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.listMedicalTechnologies("CHECK", null, null, 1, 101))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        verify(li, never()).pushExamExecution(anyString(), any());
        verify(li, never()).listMedicalTechnologies(any(), any(), any(), any(), any());
    }
}
