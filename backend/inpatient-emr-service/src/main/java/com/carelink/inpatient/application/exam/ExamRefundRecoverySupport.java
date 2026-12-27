package com.carelink.inpatient.application.exam;

import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;

import java.math.BigDecimal;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * 检查退款与补偿恢复（从 ExamCancelService 抽取，行为不变）：
 * 已停执行（STOPPED）订单的退款重试恢复，以及退款调用/响应校验/失败落补偿单。
 * 退款成功后的本地收尾（finalizeCancel）仍由 ExamCancelService 以回调提供。
 */
final class ExamRefundRecoverySupport {

    private final ExamDomainSupport support;
    private CompensationEnqueuer compensationEnqueuer;

    ExamRefundRecoverySupport(ExamDomainSupport support) {
        this.support = support;
    }

    /** 补偿落单（可选注入，生产由 Spring 经 ExamCancelService 转交）。 */
    void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }

    /**
     * 检查退款补偿恢复（补偿扫描调用）：cancelState=STOPPED（已停执行、退款未确认）
     * 以原幂等键重试退款并收尾；已取消视为完成。
     * refundAndFinalize 在订单锁内以锁内重读的订单与归一化原因回调。
     */
    boolean recoverStoppedRefund(long orderId, String reason,
            BiConsumer<ExamOrderEntity, String> refundAndFinalize) {
        ExamOrderEntity order = support.orderMapper.selectById(orderId);
        if (order == null || "CANCELLED".equals(order.getCancelState())) {
            return true;
        }
        if (!"STOPPED".equals(order.getCancelState())) {
            return false;
        }
        ReentrantLock lock = support.orderLock(orderId);
        lock.lock();
        try {
            ExamOrderEntity fresh = support.orderMapper.selectById(orderId);
            if (fresh == null || "CANCELLED".equals(fresh.getCancelState())) {
                return true;
            }
            if (!"STOPPED".equals(fresh.getCancelState())) {
                return false;
            }
            refundAndFinalize.accept(fresh, reason == null ? "" : reason);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 调 PAY 退款并校验响应；失败保留 STOPPED 并落补偿单（扫描以同幂等键重试），
     * 异常原样/归一化抛出，调用方不得继续本地收尾。
     */
    void refundOrEnqueue(long orderId, String examOrderNo, String payOrderNo,
            String reason, BigDecimal totalAmount) {
        try {
            BillingPort.RefundView refund = support.billingPort.refundPayOrder(
                    new BillingPort.RefundRequest(
                            payOrderNo,
                            BillingPort.BIZ_TYPE_EXAM_ORDER,
                            examOrderNo,
                            BillingPort.REFUND_REASON_EXAM_CANCEL,
                            reason
                    ),
                    IdempotencyKeys.fit("pay-refund:" + examOrderNo)
            );
            boolean valid = refund != null
                    && "SUCCESS".equals(refund.status())
                    && refund.payOrderNo() != null
                    && payOrderNo.equals(refund.payOrderNo())
                    && refund.refundNo() != null
                    && !refund.refundNo().isBlank()
                    && refund.refundAmount() != null
                    && totalAmount != null
                    && refund.refundAmount().compareTo(totalAmount) == 0;
            if (!valid) {
                throw new DomainExceptions.ExternalServiceException("退款响应校验失败，保留撤销停止状态");
            }
        } catch (RuntimeException ex) {
            // 退款失败保留 STOPPED 并落补偿单，扫描以同幂等键重试，不再只靠人工重走撤销。
            if (compensationEnqueuer != null) {
                compensationEnqueuer.enqueueRefundExam(orderId, reason);
            }
            // 退款失败或响应不合法保留 cancelState=STOPPED，允许后续重试。
            if (ex instanceof DomainExceptions.ExternalServiceException external) {
                throw external;
            }
            throw new DomainExceptions.ExternalServiceException("退款失败，可重试撤销", ex);
        }
    }
}
