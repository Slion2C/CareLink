package com.carelink.inpatient.application.exam;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.exam.ExamModels.ExamCancelRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamOrderView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class ExamCancelService {

    private final ExamDomainSupport support;
    private final ExamOrderMapper orderMapper;
    private final ExamRequestMapper requestMapper;
    private final BillingPort billingPort;
    private final LiExamPort liExamPort;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;

    public ExamCancelService(ExamDomainSupport support) {
        this.support = support;
        this.orderMapper = support.orderMapper;
        this.requestMapper = support.requestMapper;
        this.billingPort = support.billingPort;
        this.liExamPort = support.liExamPort;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
    }

    public ExamOrderView cancelExamOrder(String examOrderId, String idempotencyKey, ExamCancelRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(ExamDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        long orderId = ClinicalIds.parsePositiveId(examOrderId, "检查申请单编号");
        String body = support.idempotentBody("SH-EXAM-06|" + orderId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-06", idempotencyKey, body, () -> {
            ValidatedCancel valid = validateCancel(command);
            ReentrantLock lock = support.orderLock(orderId);
            lock.lock();
            try {
                return doCancel(orderId, doctorId, valid);
            } finally {
                lock.unlock();
            }
        });
    }

    private ExamOrderView doCancel(long orderId, String doctorId, ValidatedCancel valid) {
        CancelStart start = transactionTemplate.execute(status -> prepareCancel(orderId, doctorId, valid));
        if (start == null) {
            throw new IllegalStateException("撤销准备事务返回为空");
        }
        if (start.finished()) {
            return start.view();
        }
        int expectedVersion = start.expectedVersion();
        String payOrderNo = start.payOrderNo();
        CancelPhase phase = start.phase();
        if (phase == CancelPhase.RECOVER_SUBMIT) {
            // SUBMITTING 孤儿单回收：用提交阶段相同确定性键向 PAY-C01 核实/取回远端缴费单。
            BillingPort.PayOrderView recovered;
            try {
                recovered = billingPort.createPayOrder(
                        start.payCreateRequest(),
                        IdempotencyKeys.fit("exam-pay:" + start.examOrderNo())
                );
                ExamPaymentSyncService.validatePayOrderCreatedView(recovered, start.examOrderNo(), start.payCreateRequest().amount());
            } catch (RuntimeException ex) {
                RuntimeException normalized = ExamPaymentSyncService.isDeterministicPayCreateRejection(ex)
                        ? ex
                        : normalizeCancelExternalFailure(ex, "缴费建单核实失败，不能取消");
                restoreCancelState(orderId, "REQUESTED", "NONE", expectedVersion,
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            try {
                Integer recoveredVersion = transactionTemplate.execute(status -> persistRecoveredPayOrder(
                        orderId, start.expectedVersion(), start.examOrderNo(), recovered.payOrderNo()));
                expectedVersion = recoveredVersion == null ? start.expectedVersion() : recoveredVersion;
                payOrderNo = recovered.payOrderNo();
            } catch (RuntimeException ex) {
                RuntimeException normalized = normalizeCancelExternalFailure(ex, "回收提交缴费单落盘失败");
                restoreCancelState(orderId, "REQUESTED", "NONE", start.expectedVersion(),
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            phase = CancelPhase.CLOSE_PAY;
        }
        if (phase == CancelPhase.CLOSE_PAY) {
            final String closePayOrderNo = payOrderNo;
            try {
                BillingPort.ClosePayOrderView closed = billingPort.closePayOrder(
                        new BillingPort.ClosePayOrderRequest(
                                closePayOrderNo,
                                BillingPort.BIZ_TYPE_EXAM_ORDER,
                                start.examOrderNo(),
                                BillingPort.CLOSE_REASON_EXAM_CANCEL
                        ),
                        IdempotencyKeys.fit("pay-close:" + start.examOrderNo())
                );
                if (closed == null
                        || !"CLOSED".equals(closed.status())
                        || closePayOrderNo == null
                        || !closePayOrderNo.equals(closed.payOrderNo())) {
                    throw new DomainExceptions.ExternalServiceException("关单响应校验失败");
                }
            } catch (RuntimeException ex) {
                RuntimeException normalized = normalizeCancelExternalFailure(ex, "关闭缴费单失败");
                restoreCancelState(orderId, "REQUESTED", "NONE", expectedVersion,
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            return finalizeCancel(orderId, expectedVersion, true, "CLOSED");
        }
        if (phase == CancelPhase.LI_CANCEL) {
            try {
                // LI-EXAM-05 按 07 文档传全部分项 ID；stoppedRequestIds 须覆盖全部请求 ID
                // （兼容旧 cancelled=true），未确认全停不进入退款。
                LiExamPort.ExamExecutionCancelResult result = liExamPort.cancelExamExecution(
                        Long.toString(orderId),
                        start.examRequestIds(),
                        valid.reason() == null ? "" : valid.reason(),
                        IdempotencyKeys.fit("li-cancel:" + start.examOrderNo())
                );
                if (result == null || !result.isCancelledFor(start.examRequestIds())) {
                    throw new DomainExceptions.StateConflictException("检查系统拒绝停止检查执行");
                }
            } catch (RuntimeException ex) {
                RuntimeException normalized = normalizeCancelExternalFailure(ex, "停止检查执行失败");
                restoreCancelState(orderId, "REQUESTED", "NONE", expectedVersion,
                        start.requestedByThisAttempt(), normalized);
                throw normalized;
            }
            markStopped(orderId, expectedVersion);
            return refundAndFinalize(
                    orderId,
                    start.examOrderNo(),
                    payOrderNo,
                    valid.reason(),
                    expectedVersion,
                    start.totalAmount()
            );
        }
        if (phase == CancelPhase.REFUND) {
            return refundAndFinalize(
                    orderId,
                    start.examOrderNo(),
                    payOrderNo,
                    valid.reason(),
                    expectedVersion,
                    start.totalAmount()
            );
        }
        throw new IllegalStateException("未知撤销阶段");
    }

    private CancelStart prepareCancel(long orderId, String doctorId, ValidatedCancel valid) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        support.assertOrderDoctor(order, doctorId);
        if ("REQUESTED".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("该检查申请正在撤销处理中，请稍后查询");
        }
        if (!Objects.equals(order.getVersion(), valid.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "检查申请版本不一致，请刷新后重试");
        }
        if ("CANCELLED".equals(order.getCancelState())) {
            return CancelStart.finished(support.readOrderView(orderId));
        }
        List<ExamRequestEntity> requests = support.loadRequests(orderId);
        for (ExamRequestEntity request : requests) {
            if ("ASSIGNED".equals(request.getExamState())
                    || "EXECUTING".equals(request.getExamState())
                    || "DONE".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("检查分项已进入执行或完成，不能撤销");
            }
        }
        LocalDateTime now = support.now();
        String payOrderNo = order.getPayOrderNo();
        String payStatus = order.getPayStatus();
        String cancelState = order.getCancelState();
        boolean payOrderMissing = payOrderNo == null || payOrderNo.isBlank();
        if (payOrderMissing && "SUBMITTING".equals(payStatus)) {
            // 提交意图不确定：不得直接本地取消，先置 REQUESTED 并回收/关闭远端缴费单。
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可回收缴费单: " + cancelState);
            }
            if (order.getPayerUserId() == null) {
                throw new DomainExceptions.StateConflictException("检查申请提交状态异常：缺少付款账号");
            }
            BillingPort.PaymentCreateRequest payCreate = support.buildPayCreateRequest(
                    order, requests, ExamDomainSupport.idText(order.getPayerUserId()), order.getTotalAmount());
            setCancelRequested(orderId, valid.version(), now);
            return CancelStart.phase(
                    CancelPhase.RECOVER_SUBMIT,
                    order.getExamOrderNo(),
                    null,
                    valid.version(),
                    true,
                    order.getTotalAmount(),
                    payCreate
            );
        }
        if (payOrderMissing) {
            if (payStatus != null) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请缴费状态异常，不能直接取消: " + payStatus);
            }
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可直接取消: " + cancelState);
            }
            // 分支 1：OPENED / 无缴费单，直接撤销。
            markCancelled(order, requests, null, now, valid.version());
            return CancelStart.finished(support.readOrderView(orderId));
        }
        if ("PENDING_PAYMENT".equals(payStatus)) {
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可进入关单流程: " + cancelState);
            }
            setCancelRequested(orderId, valid.version(), now);
            return CancelStart.phase(
                    CancelPhase.CLOSE_PAY,
                    order.getExamOrderNo(),
                    payOrderNo,
                    valid.version(),
                    true,
                    order.getTotalAmount(),
                    null
            );
        }
        if ("PAID".equals(payStatus)) {
            if ("STOPPED".equals(cancelState)) {
                return CancelStart.phase(
                        CancelPhase.REFUND,
                        order.getExamOrderNo(),
                        payOrderNo,
                        valid.version(),
                        false,
                        order.getTotalAmount(),
                        null
                );
            }
            if (!"NONE".equals(cancelState)) {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请撤销状态不可进入撤销流程: " + cancelState);
            }
            setCancelRequested(orderId, valid.version(), now);
            return CancelStart.phase(
                    CancelPhase.LI_CANCEL,
                    order.getExamOrderNo(),
                    payOrderNo,
                    valid.version(),
                    true,
                    order.getTotalAmount(),
                    null,
                    requests.stream().map(row -> Long.toString(row.getId())).toList()
            );
        }
        throw new DomainExceptions.StateConflictException(
                "当前检查申请状态不可撤销: payStatus=" + payStatus
                        + ", cancelState=" + cancelState);
    }

    private void setCancelRequested(long orderId, int expectedVersion, LocalDateTime now) {
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, expectedVersion)
                .eq(ExamOrderEntity::getCancelState, "NONE")
                .set(ExamOrderEntity::getCancelState, "REQUESTED")
                .set(ExamOrderEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
    }

    private int persistRecoveredPayOrder(long orderId, int expectedVersion, String examOrderNo, String payOrderNo) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        if (!"REQUESTED".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销状态已变化，不能落盘回收缴费单");
        }
        if (!Objects.equals(order.getVersion(), expectedVersion)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        if (!examOrderNo.equals(order.getExamOrderNo())) {
            throw new DomainExceptions.StateConflictException("检查申请单号不一致");
        }
        if (order.getPayOrderNo() != null && !order.getPayOrderNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("检查申请已存在缴费单");
        }
        if (!"SUBMITTING".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请缴费状态已变化");
        }
        List<ExamRequestEntity> requests = support.loadRequests(orderId);
        if (requests.isEmpty()) {
            throw new DomainExceptions.StateConflictException("检查申请没有分项");
        }
        for (ExamRequestEntity request : requests) {
            if (!"OPENED".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("检查申请分项状态已变化，不能落盘回收缴费单");
            }
        }
        LocalDateTime now = support.now();
        int newVersion = expectedVersion + 1;
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, expectedVersion)
                .eq(ExamOrderEntity::getCancelState, "REQUESTED")
                .set(ExamOrderEntity::getPayOrderNo, payOrderNo)
                .set(ExamOrderEntity::getPayStatus, "PENDING_PAYMENT")
                .set(ExamOrderEntity::getVersion, newVersion)
                .set(ExamOrderEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        for (ExamRequestEntity request : requests) {
            int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
            int requestUpdated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                    .eq(ExamRequestEntity::getId, request.getId())
                    .eq(ExamRequestEntity::getVersion, requestVersion)
                    .set(ExamRequestEntity::getExamState, "PENDING_PAY")
                    .set(ExamRequestEntity::getVersion, requestVersion + 1)
                    .set(ExamRequestEntity::getUpdatedAt, now));
            if (requestUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
            }
        }
        return newVersion;
    }

    private void markStopped(long orderId, int expectedVersion) {
        transactionTemplate.executeWithoutResult(status -> {
            ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
            if (order == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            if ("CANCELLED".equals(order.getCancelState())) {
                return;
            }
            if (!Objects.equals(order.getVersion(), expectedVersion)) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
            if ("STOPPED".equals(order.getCancelState())) {
                return;
            }
            if (!"REQUESTED".equals(order.getCancelState())) {
                throw new DomainExceptions.StateConflictException("检查申请撤销状态异常，不能落盘 STOPPED");
            }
            int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                    .eq(ExamOrderEntity::getId, orderId)
                    .eq(ExamOrderEntity::getVersion, expectedVersion)
                    .eq(ExamOrderEntity::getCancelState, "REQUESTED")
                    .set(ExamOrderEntity::getCancelState, "STOPPED")
                    .set(ExamOrderEntity::getUpdatedAt, support.now()));
            if (updated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
        });
    }

    private ExamOrderView refundAndFinalize(long orderId, String examOrderNo, String payOrderNo,
            String reason, int expectedVersion, BigDecimal totalAmount) {
        try {
            BillingPort.RefundView refund = billingPort.refundPayOrder(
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
            // 退款失败或响应不合法保留 cancelState=STOPPED，允许后续重试。
            if (ex instanceof DomainExceptions.ExternalServiceException external) {
                throw external;
            }
            throw new DomainExceptions.ExternalServiceException("退款失败，可重试撤销", ex);
        }
        return finalizeCancel(orderId, expectedVersion, true, "REFUNDED");
    }

    private ExamOrderView finalizeCancel(long orderId, int expectedVersion, boolean setPayStatus,
            String payStatusValue) {
        return transactionTemplate.execute(status -> {
            ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
            if (order == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            if ("CANCELLED".equals(order.getCancelState())) {
                return support.readOrderView(orderId);
            }
            if (!"REQUESTED".equals(order.getCancelState())
                    && !"STOPPED".equals(order.getCancelState())) {
                throw new DomainExceptions.StateConflictException(
                        "检查申请撤销状态异常，不能完成撤销: " + order.getCancelState());
            }
            if (!Objects.equals(order.getVersion(), expectedVersion)) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
            LocalDateTime now = support.now();
            List<ExamRequestEntity> requests = support.loadRequests(orderId);
            markCancelled(order, requests, setPayStatus ? payStatusValue : null, now, expectedVersion);
            return support.readOrderView(orderId);
        });
    }

    private void markCancelled(ExamOrderEntity order, List<ExamRequestEntity> requests,
            String payStatusToSet, LocalDateTime now, int expectedVersion) {
        LambdaUpdateWrapper<ExamOrderEntity> update = new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, order.getId())
                .eq(ExamOrderEntity::getVersion, expectedVersion)
                .set(ExamOrderEntity::getCancelState, "CANCELLED")
                .set(ExamOrderEntity::getVersion, expectedVersion + 1)
                .set(ExamOrderEntity::getUpdatedAt, now);
        if (payStatusToSet != null) {
            update.set(ExamOrderEntity::getPayStatus, payStatusToSet);
        }
        int updated = orderMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        for (ExamRequestEntity request : requests) {
            if ("CANCELLED".equals(request.getExamState())) {
                continue;
            }
            int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
            int requestUpdated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                    .eq(ExamRequestEntity::getId, request.getId())
                    .eq(ExamRequestEntity::getVersion, requestVersion)
                    .set(ExamRequestEntity::getExamState, "CANCELLED")
                    .set(ExamRequestEntity::getVersion, requestVersion + 1)
                    .set(ExamRequestEntity::getUpdatedAt, now));
            if (requestUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
            }
        }
    }

    private void restoreCancelState(long orderId, String expectedState, String targetState,
            int expectedVersion, boolean requestedByThisAttempt, RuntimeException cause) {
        if (!requestedByThisAttempt) {
            return;
        }
        try {
            transactionTemplate.executeWithoutResult(status -> {
                ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
                if (order == null
                        || !expectedState.equals(order.getCancelState())
                        || !Objects.equals(order.getVersion(), expectedVersion)) {
                    return;
                }
                orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .eq(ExamOrderEntity::getVersion, expectedVersion)
                        .eq(ExamOrderEntity::getCancelState, expectedState)
                        .set(ExamOrderEntity::getCancelState, targetState)
                        .set(ExamOrderEntity::getUpdatedAt, support.now()));
            });
        } catch (RuntimeException restoreEx) {
            cause.addSuppressed(restoreEx);
        }
    }

    private static RuntimeException normalizeCancelExternalFailure(RuntimeException ex, String label) {
        if (ex instanceof DomainExceptions.StateConflictException) {
            return ex;
        }
        if (ex instanceof DomainExceptions.IdempotencyConflictException) {
            // joint 模式远端 409 会映射为 50008；撤销中的业务状态拒绝统一归一化为 409/50005。
            return new DomainExceptions.StateConflictException(label + ": " + ex.getMessage());
        }
        if (ex instanceof DomainExceptions.ExternalServiceException) {
            return ex;
        }
        return new DomainExceptions.ExternalServiceException(label, ex);
    }

    private ValidatedCancel validateCancel(ExamCancelRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("撤销请求不能为空");
        }
        if (command.version() == null || command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        String reason = ExamDomainSupport.optionalTrim(command.reason());
        if (reason != null && reason.length() > 255) {
            throw new DomainExceptions.ValidationException("撤销原因不能超过 255 字");
        }
        return new ValidatedCancel(command.version(), reason);
    }

    private record ValidatedCancel(int version, String reason) {
    }

    private enum CancelPhase {
        RECOVER_SUBMIT,
        CLOSE_PAY,
        LI_CANCEL,
        REFUND
    }

    private record CancelStart(boolean finished, ExamOrderView view, CancelPhase phase, String examOrderNo,
            String payOrderNo, int expectedVersion, boolean requestedByThisAttempt, BigDecimal totalAmount,
            BillingPort.PaymentCreateRequest payCreateRequest, List<String> examRequestIds) {
        private static CancelStart finished(ExamOrderView view) {
            return new CancelStart(true, view, null, null, null, 0, false, null, null, List.of());
        }

        private static CancelStart phase(CancelPhase phase, String examOrderNo, String payOrderNo,
                int expectedVersion, boolean requestedByThisAttempt, BigDecimal totalAmount,
                BillingPort.PaymentCreateRequest payCreateRequest) {
            return phase(phase, examOrderNo, payOrderNo, expectedVersion,
                    requestedByThisAttempt, totalAmount, payCreateRequest, List.of());
        }

        private static CancelStart phase(CancelPhase phase, String examOrderNo, String payOrderNo,
                int expectedVersion, boolean requestedByThisAttempt, BigDecimal totalAmount,
                BillingPort.PaymentCreateRequest payCreateRequest, List<String> examRequestIds) {
            return new CancelStart(false, null, phase, examOrderNo, payOrderNo, expectedVersion,
                    requestedByThisAttempt, totalAmount, payCreateRequest,
                    examRequestIds == null ? List.of() : List.copyOf(examRequestIds));
        }
    }
}
