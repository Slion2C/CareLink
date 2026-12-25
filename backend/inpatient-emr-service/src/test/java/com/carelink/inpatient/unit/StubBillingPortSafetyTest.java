package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubBillingPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StubBillingPortSafetyTest {

    private final StubBillingPort port = new StubBillingPort();

    @Test
    void pipeCharactersCannotHideADifferentPayerOrPatient() {
        BillingPort.PaymentItem item = line("100.00", "2", "200.00");
        BillingPort.PaymentCreateRequest first = order("JS-PIPE", "u", "p|x", "t", item);
        BillingPort.PaymentCreateRequest collided = order("JS-PIPE", "u|p", "x", "t", item);

        BillingPort.PayOrderView created = port.createPayOrder(first);
        assertThatThrownBy(() -> port.createPayOrder(collided))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(port.queryPayOrder(created.payOrderNo()).status()).isEqualTo("PENDING_PAYMENT");
    }

    @Test
    void markPaidIsVisibleAndConcurrentRefundsReturnTheOriginalRefund() throws Exception {
        BillingPort.PaymentItem item = line("100.00", "2", "200.00");
        BillingPort.PayOrderView created = port.createPayOrder(order("JS-RACE", "U-10001", "P-10001", "住院结算费用", item));
        port.markPaid(created.payOrderNo());
        assertThat(port.queryPayOrder(created.payOrderNo()).status()).isEqualTo("PAID");

        BillingPort.RefundRequest refund = new BillingPort.RefundRequest(
                created.payOrderNo(), BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS-RACE",
                BillingPort.REFUND_REASON_INPATIENT_CANCEL, "取消"
        );
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Future<BillingPort.RefundView>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return port.refundPayOrder(refund);
                }));
            }
            String refundNo = null;
            for (Future<BillingPort.RefundView> future : futures) {
                BillingPort.RefundView view = future.get();
                assertThat(view.status()).isEqualTo("SUCCESS");
                assertThat(view.payOrderNo()).isEqualTo(created.payOrderNo());
                if (refundNo == null) {
                    refundNo = view.refundNo();
                }
                assertThat(view.refundNo()).isEqualTo(refundNo);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(port.queryPayOrder(created.payOrderNo()).status()).isEqualTo("REFUNDED");
        assertThat(port.refundPayOrder(refund).refundNo()).startsWith("RF-");
    }

    @Test
    void closePayOrderIsConcurrentIdempotentAndRejectsConflictsAndPaidOrders() throws Exception {
        BillingPort.PaymentItem examItem = new BillingPort.PaymentItem(
                "9001", "EXAM_FEE", "胸部CT", new BigDecimal("260.00"), BigDecimal.ONE, new BigDecimal("260.00"));
        BillingPort.PaymentCreateRequest examOrder = new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-RACE", "U-10001", "P-10001",
                "门诊检查费用", new BigDecimal("260.00"), List.of(examItem));
        BillingPort.PayOrderView created = port.createPayOrder(examOrder);
        BillingPort.ClosePayOrderRequest close = new BillingPort.ClosePayOrderRequest(
                created.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-RACE",
                BillingPort.CLOSE_REASON_EXAM_CANCEL);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Future<BillingPort.ClosePayOrderView>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return port.closePayOrder(close, "close-same-key");
                }));
            }
            String closedAt = null;
            for (Future<BillingPort.ClosePayOrderView> future : futures) {
                BillingPort.ClosePayOrderView view = future.get();
                assertThat(view.status()).isEqualTo("CLOSED");
                if (closedAt == null) {
                    closedAt = view.closedAt().toString();
                }
                assertThat(view.closedAt().toString()).isEqualTo(closedAt);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(port.queryPayOrder(created.payOrderNo()).status()).isEqualTo("CLOSED");

        BillingPort.ClosePayOrderRequest differentBody = new BillingPort.ClosePayOrderRequest(
                created.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-OTHER",
                BillingPort.CLOSE_REASON_EXAM_CANCEL);
        assertThatThrownBy(() -> port.closePayOrder(differentBody, "close-same-key"))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThatThrownBy(() -> port.closePayOrder(differentBody, "close-other-key"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        BillingPort.PayOrderView paid = port.createPayOrder(new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-PAID", "U-10001", "P-10001",
                "门诊检查费用", new BigDecimal("260.00"), List.of(examItem)));
        port.markPaid(paid.payOrderNo());
        assertThatThrownBy(() -> port.closePayOrder(new BillingPort.ClosePayOrderRequest(
                paid.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-PAID",
                BillingPort.CLOSE_REASON_EXAM_CANCEL)))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        BillingPort.PayOrderView refunded = port.createPayOrder(new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-REFUND", "U-10001", "P-10001",
                "门诊检查费用", new BigDecimal("260.00"), List.of(examItem)));
        port.markPaid(refunded.payOrderNo());
        port.refundPayOrder(new BillingPort.RefundRequest(
                refunded.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-REFUND",
                BillingPort.REFUND_REASON_EXAM_CANCEL, "取消"));
        assertThatThrownBy(() -> port.closePayOrder(new BillingPort.ClosePayOrderRequest(
                refunded.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-REFUND",
                BillingPort.CLOSE_REASON_EXAM_CANCEL)))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
    }

    @Test
    void explicitIdempotencyKeyMustBeOneToSixtyFourCharacters() {
        BillingPort.PaymentItem item = line("100.00", "2", "200.00");
        BillingPort.PaymentCreateRequest request = order("JS-KEY", "U-10001", "P-10001", "住院结算费用", item);
        assertThatThrownBy(() -> port.createPayOrder(request, ""))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.createPayOrder(request, "k".repeat(65)))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        String longBatch = "B".repeat(80);
        BillingPort.PaymentCreateRequest longRequest = order(longBatch, "U-10001", "P-10001", "住院结算费用", item);
        BillingPort.PayOrderView first = port.createPayOrder(longRequest);
        BillingPort.PayOrderView replay = port.createPayOrder(longRequest);
        assertThat(replay.payOrderNo()).isEqualTo(first.payOrderNo());
    }

    @Test
    void payOrderNoSurvivesRestartWithoutCollidingWithEarlierPatients() {
        BillingPort.PaymentItem item = line("100.00", "2", "200.00");
        // 重启前：已出院患者占用了他的缴费单号（旧实现即 PAY-1）。
        StubBillingPort beforeRestart = new StubBillingPort();
        BillingPort.PayOrderView discharged = beforeRestart.createPayOrder(
                order("SET20261225DISCHARGED", "U-10001", "P-10001", "住院结算费用", item));

        // 重启后内存清空：新批次不得重新生成已占用的单号（旧序列重置为 1
        // 会撞 uk_discharge_pay_order_no 死锁），同批次重试仍返回同一单号。
        StubBillingPort afterRestart = new StubBillingPort();
        BillingPort.PayOrderView nextPatient = afterRestart.createPayOrder(
                order("SET20261225NEXT", "U-10002", "P-10002", "住院结算费用", item));
        assertThat(nextPatient.payOrderNo()).isNotEqualTo(discharged.payOrderNo());
        assertThat(nextPatient.payOrderNo()).isNotEqualTo("PAY-1");
        assertThat(nextPatient.payOrderNo()).hasSizeLessThanOrEqualTo(32);

        BillingPort.PayOrderView sameBatchAfterRestart = afterRestart.createPayOrder(
                order("SET20261225DISCHARGED", "U-10001", "P-10001", "住院结算费用", item));
        assertThat(sameBatchAfterRestart.payOrderNo()).isEqualTo(discharged.payOrderNo());

        // 不同业务类型即使批次号相同也不得同号。
        BillingPort.PaymentItem examItem = new BillingPort.PaymentItem(
                "9001", "EXAM_FEE", "胸部CT", new BigDecimal("260.00"), BigDecimal.ONE, new BigDecimal("260.00"));
        BillingPort.PayOrderView exam = afterRestart.createPayOrder(new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER, "SET20261225NEXT", "U-10002", "P-10002",
                "门诊检查费用", new BigDecimal("260.00"), List.of(examItem)));
        assertThat(exam.payOrderNo()).isNotEqualTo(nextPatient.payOrderNo());
    }

    @Test
    void sameBatchRetryReturnsSamePayOrderNoWithoutDuplicating() {
        BillingPort.PaymentItem item = line("100.00", "2", "200.00");
        BillingPort.PaymentCreateRequest request =
                order("SET20261225RETRY", "U-10001", "P-10001", "住院结算费用", item);

        BillingPort.PayOrderView first = port.createPayOrder(request);
        BillingPort.PayOrderView retry = port.createPayOrder(request);
        BillingPort.PayOrderView retryWithKey = port.createPayOrder(request, "retry-key-1");

        assertThat(retry.payOrderNo()).isEqualTo(first.payOrderNo());
        assertThat(retryWithKey.payOrderNo()).isEqualTo(first.payOrderNo());
        assertThat(port.queryPayOrder(first.payOrderNo()).bizOrderNo()).isEqualTo("SET20261225RETRY");

        // 退款号 RF- 前缀后仍不超 refund_no 的 VARCHAR(32)。
        port.markPaid(first.payOrderNo());
        BillingPort.RefundView refund = port.refundPayOrder(new BillingPort.RefundRequest(
                first.payOrderNo(), BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "SET20261225RETRY",
                BillingPort.REFUND_REASON_INPATIENT_CANCEL, "取消"));
        assertThat(refund.refundNo()).hasSizeLessThanOrEqualTo(32);
    }

    private static BillingPort.PaymentItem line(String price, String quantity, String amount) {
        return new BillingPort.PaymentItem("81001", "BED_FEE", "床位费",
                new BigDecimal(price), new BigDecimal(quantity), new BigDecimal(amount));
    }

    private static BillingPort.PaymentCreateRequest order(
            String bizOrderNo, String userId, String patientId, String title, BillingPort.PaymentItem item
    ) {
        return new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, bizOrderNo, userId, patientId,
                title, item.amount(), List.of(item)
        );
    }
}
