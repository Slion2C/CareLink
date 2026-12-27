package com.carelink.inpatient.application.exam;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.exam.ExamModels.ExamOrderView;
import com.carelink.inpatient.application.exam.ExamModels.ExamRequestView;
import com.carelink.inpatient.application.exam.ExamModels.ExamSubmitRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class ExamPaymentSyncService {

    private static final Logger log = LoggerFactory.getLogger(ExamPaymentSyncService.class);

    private final ExamDomainSupport support;
    private final ExamOrderMapper orderMapper;
    private final ExamRequestMapper requestMapper;
    private final BillingPort billingPort;
    private final LiExamPort liExamPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;

    public ExamPaymentSyncService(ExamDomainSupport support) {
        this.support = support;
        this.orderMapper = support.orderMapper;
        this.requestMapper = support.requestMapper;
        this.billingPort = support.billingPort;
        this.liExamPort = support.liExamPort;
        this.staffPort = support.staffPort;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
    }

    public ExamOrderView submitExamOrder(
            String examOrderId,
            String idempotencyKey,
            ExamSubmitRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(ExamDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        long orderId = ClinicalIds.parsePositiveId(examOrderId, "检查申请单编号");
        String body = support.idempotentBody("SH-EXAM-02|" + orderId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-02:" + orderId, idempotencyKey, body, () -> {
            ValidatedSubmit valid = validateSubmit(command);
            ExamOrderEntity snapshot = orderMapper.selectById(orderId);
            if (snapshot == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            support.assertOrderDoctor(snapshot, doctorId);
            staffPort.requireOutpatientDoctor(doctorId, Long.toString(snapshot.getDepartmentId()));
            ReentrantLock lock = support.orderLock(orderId);
            lock.lock();
            try {
                return doSubmit(orderId, doctorId, valid);
            } finally {
                lock.unlock();
            }
        });
    }

    private ExamOrderView doSubmit(long orderId, String doctorId, ValidatedSubmit valid) {
        // 阶段 1：短事务锁单落盘/复用 SUBMITTING 提交意图，释放行锁后再调用 PAY-C01。
        SubmitPreparation preparation = transactionTemplate.execute(status -> prepareSubmitInTx(orderId, doctorId, valid));
        if (preparation == null) {
            throw new IllegalStateException("提交准备事务返回为空");
        }
        // 阶段 2：事务外调用 PAY-C01（确定性幂等键），避免持有数据库行锁等待跨组网络。
        BillingPort.PayOrderView payOrder;
        try {
            payOrder = billingPort.createPayOrder(
                    preparation.payRequest(),
                    IdempotencyKeys.fit("exam-pay:" + preparation.examOrderNo())
            );
        } catch (RuntimeException ex) {
            if (isDeterministicPayCreateRejection(ex)) {
                rollbackSubmitting(orderId, preparation);
                throw ex;
            }
            if (ex instanceof DomainExceptions.ExternalServiceException external) {
                throw external;
            }
            throw new DomainExceptions.ExternalServiceException("缴费建单失败，可重试提交", ex);
        }
        validatePayOrderCreatedView(payOrder, preparation.examOrderNo(), preparation.payRequest().amount());
        // 阶段 3：短事务校验并落盘 PENDING_PAYMENT 与分项 PENDING_PAY。
        return transactionTemplate.execute(status -> finalizeSubmitInTx(orderId, doctorId, valid, preparation, payOrder));
    }

    private SubmitPreparation prepareSubmitInTx(long orderId, String doctorId, ValidatedSubmit valid) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        support.assertOrderDoctor(order, doctorId);
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能提交缴费");
        }
        if (!Objects.equals(order.getVersion(), valid.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "检查申请版本不一致，请刷新后重试");
        }
        List<ExamRequestEntity> requests = support.loadRequests(orderId);
        if (requests.isEmpty()) {
            throw new DomainExceptions.StateConflictException("检查申请没有可提交的分项");
        }
        for (ExamRequestEntity request : requests) {
            if (!"OPENED".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("仅全部待提交分项可以提交缴费");
            }
        }
        String payOrderNo = order.getPayOrderNo();
        String payStatus = order.getPayStatus();
        if (payOrderNo == null || payOrderNo.isBlank()) {
            if (payStatus == null) {
                // 首次提交：落盘 payerUserId + SUBMITTING，version 暂不递增，释放行锁。
                LocalDateTime now = support.now();
                int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .eq(ExamOrderEntity::getVersion, order.getVersion())
                        .eq(ExamOrderEntity::getCancelState, "NONE")
                        .set(ExamOrderEntity::getPayerUserId, valid.payerUserIdLong())
                        .set(ExamOrderEntity::getPayStatus, "SUBMITTING")
                        .set(ExamOrderEntity::getUpdatedAt, now));
                if (updated != 1) {
                    throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
                }
            } else if ("SUBMITTING".equals(payStatus)) {
                // 异常恢复重入：必须与首次提交付款账号一致，复用原提交意图。
                if (order.getPayerUserId() == null
                        || !Objects.equals(order.getPayerUserId(), valid.payerUserIdLong())) {
                    throw new DomainExceptions.StateConflictException("提交缴费恢复时 payerUserId 与首次提交不一致");
                }
            } else {
                throw new DomainExceptions.StateConflictException(
                        "当前检查申请缴费状态不可提交: " + payStatus);
            }
        } else {
            throw new DomainExceptions.StateConflictException("检查申请已提交缴费，不能重复提交");
        }
        BillingPort.PaymentCreateRequest payRequest = support.buildPayCreateRequest(
                order, requests, valid.payerUserId(), order.getTotalAmount());
        return new SubmitPreparation(order.getExamOrderNo(), payRequest);
    }

    private void rollbackSubmitting(long orderId, SubmitPreparation preparation) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
                if (order == null
                        || (order.getPayOrderNo() != null && !order.getPayOrderNo().isBlank())
                        || !"SUBMITTING".equals(order.getPayStatus())
                        || !"NONE".equals(order.getCancelState())
                        || !preparation.payRequest().userId().equals(ExamDomainSupport.idText(order.getPayerUserId()))) {
                    return;
                }
                orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .eq(ExamOrderEntity::getCancelState, "NONE")
                        .eq(ExamOrderEntity::getPayStatus, "SUBMITTING")
                        .set(ExamOrderEntity::getPayStatus, null)
                        .set(ExamOrderEntity::getPayerUserId, null)
                        .set(ExamOrderEntity::getUpdatedAt, support.now()));
            });
        } catch (RuntimeException ex) {
            log.warn("回滚 SUBMITTING 失败 orderId={}", orderId, ex);
        }
    }

    private ExamOrderView finalizeSubmitInTx(
            long orderId,
            String doctorId,
            ValidatedSubmit valid,
            SubmitPreparation preparation,
            BillingPort.PayOrderView payOrder
    ) {
        validatePayOrderCreatedView(payOrder, preparation.examOrderNo(), preparation.payRequest().amount());
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        support.assertOrderDoctor(order, doctorId);
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能完成提交缴费");
        }
        if (!Objects.equals(order.getVersion(), valid.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "检查申请版本不一致，请刷新后重试");
        }
        if (order.getPayOrderNo() != null && !order.getPayOrderNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("检查申请已存在缴费单，不能重复落盘");
        }
        if (!"SUBMITTING".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请提交状态已变化，不能完成落盘");
        }
        List<ExamRequestEntity> requests = support.loadRequests(orderId);
        if (requests.isEmpty()) {
            throw new DomainExceptions.StateConflictException("检查申请没有可提交的分项");
        }
        for (ExamRequestEntity request : requests) {
            if (!"OPENED".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("仅全部待提交分项可以提交缴费");
            }
        }
        LocalDateTime now = support.now();
        int orderVersion = order.getVersion() == null ? 0 : order.getVersion();
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, orderVersion)
                .set(ExamOrderEntity::getPayOrderNo, payOrder.payOrderNo())
                .set(ExamOrderEntity::getPayStatus, "PENDING_PAYMENT")
                .set(ExamOrderEntity::getVersion, orderVersion + 1)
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
        return support.readOrderView(orderId);
    }

    static boolean isDeterministicPayCreateRejection(RuntimeException ex) {
        return ex instanceof DomainExceptions.ValidationException
                || ex instanceof DomainExceptions.AccessDeniedForResourceException
                || ex instanceof DomainExceptions.ResourceNotFoundException;
    }

    static void validatePayOrderCreatedView(
            BillingPort.PayOrderView view,
            String examOrderNo,
            BigDecimal expectedAmount
    ) {
        if (view == null
                || view.payOrderNo() == null
                || view.payOrderNo().isBlank()
                || !examOrderNo.equals(view.bizOrderNo())
                || view.amount() == null
                || expectedAmount == null
                || view.amount().compareTo(expectedAmount) != 0) {
            throw new DomainExceptions.ExternalServiceException("缴费建单返回校验失败");
        }
    }

    public ExamOrderView syncPayment(String examOrderId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireRole(ExamDomainSupport.DOCTOR_ROLES);
        String doctorId = support.requireCurrentDoctorId(actor);
        long orderId = ClinicalIds.parsePositiveId(examOrderId, "检查申请单编号");
        String body = "SH-EXAM-03|" + orderId;
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-03:" + orderId, idempotencyKey, body, () -> {
            ReentrantLock lock = support.orderLock(orderId);
            lock.lock();
            try {
                ExamOrderEntity snapshot = orderMapper.selectById(orderId);
                if (snapshot == null) {
                    throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
                }
                support.assertSyncAuthorized(actor, snapshot, doctorId);
                if (!"NONE".equals(snapshot.getCancelState())) {
                    throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能同步缴费");
                }
                if (snapshot.getPayOrderNo() == null || snapshot.getPayOrderNo().isBlank()) {
                    throw new DomainExceptions.StateConflictException("检查申请尚未提交缴费");
                }
                BillingPort.PayOrderStatusView payStatus = billingPort.queryPayOrder(snapshot.getPayOrderNo());
                if (payStatus == null) {
                    throw new DomainExceptions.ExternalServiceException("缴费查询返回为空");
                }
                if (!"PAID".equals(payStatus.status())) {
                    // 不信任前端，未支付时保持本地真实状态，不伪造 PAID。
                    return support.readOrderView(orderId);
                }
                verifyPaidOrder(snapshot, payStatus);
                // 授权已在事务外远程校验；事务内只复核开单医生/科室未变（事务内 Feign 清零）。
                Long authorizedDoctorId = snapshot.getDoctorId();
                Long authorizedDepartmentId = snapshot.getDepartmentId();
                transactionTemplate.execute(status -> markPaidInTx(orderId, authorizedDoctorId, authorizedDepartmentId));
                // 推送前从 DB 复核，已进入撤销或非 PAID 立即中止不推送。
                ExamOrderEntity beforePush = orderMapper.selectById(orderId);
                if (beforePush == null
                        || !"NONE".equals(beforePush.getCancelState())
                        || !"PAID".equals(beforePush.getPayStatus())) {
                    throw new DomainExceptions.StateConflictException("检查申请已进入撤销或非已支付状态，终止推送执行任务");
                }
                ExamOrderView paidView = support.readOrderView(orderId);
                pushExecution(paidView);
                // 推送后复核（多实例场景下若撤销已抢先进入），立即补偿 LI-EXAM-05 停止执行。
                ExamOrderEntity afterPush = orderMapper.selectById(orderId);
                if (afterPush != null && !"NONE".equals(afterPush.getCancelState())) {
                    compensateLiCancelAfterPush(afterPush);
                }
                return support.readOrderView(orderId);
            } finally {
                lock.unlock();
            }
        });
    }

    private ExamOrderView markPaidInTx(long orderId, Long authorizedDoctorId, Long authorizedDepartmentId) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        if (!java.util.Objects.equals(order.getDoctorId(), authorizedDoctorId)
                || !java.util.Objects.equals(order.getDepartmentId(), authorizedDepartmentId)) {
            throw new DomainExceptions.StateConflictException("检查申请归属已变化，请刷新后重试");
        }
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能同步缴费");
        }
        if (order.getPayOrderNo() == null || order.getPayOrderNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("检查申请尚未提交缴费");
        }
        List<ExamRequestEntity> requests = support.loadRequests(orderId);
        boolean needsUpdate = !"PAID".equals(order.getPayStatus())
                || requests.stream().anyMatch(request -> !"PAID".equals(request.getExamState()));
        if (!needsUpdate) {
            return support.readOrderView(orderId);
        }
        if (!"PAID".equals(order.getPayStatus()) && !"PENDING_PAYMENT".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("当前缴费状态不可同步为已支付");
        }
        LocalDateTime now = support.now();
        int orderVersion = order.getVersion() == null ? 0 : order.getVersion();
        int updated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getId, orderId)
                .eq(ExamOrderEntity::getVersion, orderVersion)
                .set(ExamOrderEntity::getPayStatus, "PAID")
                .set(ExamOrderEntity::getVersion, orderVersion + 1)
                .set(ExamOrderEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
        }
        for (ExamRequestEntity request : requests) {
            if ("PAID".equals(request.getExamState())) {
                continue;
            }
            if (!"PENDING_PAY".equals(request.getExamState())) {
                throw new DomainExceptions.StateConflictException("分项状态不可同步为已支付");
            }
            int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
            int requestUpdated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                    .eq(ExamRequestEntity::getId, request.getId())
                    .eq(ExamRequestEntity::getVersion, requestVersion)
                    .set(ExamRequestEntity::getExamState, "PAID")
                    .set(ExamRequestEntity::getVersion, requestVersion + 1)
                    .set(ExamRequestEntity::getUpdatedAt, now));
            if (requestUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
            }
        }
        return support.readOrderView(orderId);
    }

    private void verifyPaidOrder(ExamOrderEntity order, BillingPort.PayOrderStatusView payStatus) {
        if (payStatus == null || payStatus.status() == null || !"PAID".equals(payStatus.status())) {
            throw new DomainExceptions.StateConflictException("缴费单状态不是已支付");
        }
        if (payStatus.payOrderNo() == null || !order.getPayOrderNo().equals(payStatus.payOrderNo())) {
            throw new DomainExceptions.StateConflictException("缴费单号与检查申请不匹配");
        }
        if (!BillingPort.BIZ_TYPE_EXAM_ORDER.equals(payStatus.bizType())) {
            throw new DomainExceptions.StateConflictException("缴费单业务类型不匹配");
        }
        if (payStatus.bizOrderNo() == null || !order.getExamOrderNo().equals(payStatus.bizOrderNo())) {
            throw new DomainExceptions.StateConflictException("缴费单批次号与检查申请不匹配");
        }
        if (payStatus.patientId() == null
                || !String.valueOf(order.getPatientId()).equals(payStatus.patientId())) {
            throw new DomainExceptions.StateConflictException("缴费单患者与检查申请不匹配");
        }
        if (payStatus.amount() == null || payStatus.amount().compareTo(order.getTotalAmount()) != 0) {
            throw new DomainExceptions.StateConflictException("缴费单金额与检查申请不一致");
        }
        if (payStatus.paidAmount() == null || payStatus.paidAmount().compareTo(order.getTotalAmount()) < 0) {
            throw new DomainExceptions.StateConflictException("缴费实付金额不足");
        }
        if (payStatus.refundedAmount() == null || payStatus.refundedAmount().compareTo(BigDecimal.ZERO) != 0) {
            throw new DomainExceptions.StateConflictException("缴费单存在退款金额，不能同步为已支付");
        }
        if (payStatus.refundNo() != null && !payStatus.refundNo().isBlank()) {
            throw new DomainExceptions.StateConflictException("缴费单已存在退款单号，不能同步为已支付");
        }
    }

    private void compensateLiCancelAfterPush(ExamOrderEntity order) {
        try {
            List<String> requestIds = support.loadRequests(order.getId()).stream()
                    .map(row -> Long.toString(row.getId()))
                    .toList();
            LiExamPort.ExamExecutionCancelResult result = liExamPort.cancelExamExecution(
                    Long.toString(order.getId()),
                    requestIds,
                    "sync-payment补偿撤销",
                    IdempotencyKeys.fit("li-cancel-comp:" + order.getExamOrderNo())
            );
            if (result == null || !result.isCancelledFor(requestIds)) {
                log.warn("LI-EXAM-01 推送后补偿撤销未确认 orderId={}", order.getId());
            }
        } catch (RuntimeException ex) {
            log.warn("LI-EXAM-01 推送后补偿撤销调用异常 orderId={}", order.getId(), ex);
        }
    }

    private void pushExecution(ExamOrderView view) {
        List<LiExamPort.ExamExecutionItem> items = new ArrayList<>();
        for (ExamRequestView item : view.items()) {
            items.add(new LiExamPort.ExamExecutionItem(
                    item.examRequestId(),
                    item.medicalTechnologyId(),
                    item.examType(),
                    item.requestInfo(),
                    item.itemName(),
                    item.itemPrice(),
                    item.quantity()
            ));
        }
        LiExamPort.ExamExecutionPushRequest request = new LiExamPort.ExamExecutionPushRequest(
                view.examOrderId(),
                view.examOrderNo(),
                view.registrationId(),
                view.patientId(),
                view.doctorId(),
                view.payOrderNo(),
                "PAID",
                items
        );
        liExamPort.pushExamExecution(request, IdempotencyKeys.fit("li-push:" + view.examOrderNo()));
    }

    private ValidatedSubmit validateSubmit(ExamSubmitRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("提交缴费请求不能为空");
        }
        if (command.version() == null || command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        long payerUserId = ClinicalIds.parsePositiveId(command.payerUserId(), "payerUserId");
        return new ValidatedSubmit(command.version(), Long.toString(payerUserId), payerUserId);
    }

    private record ValidatedSubmit(int version, String payerUserId, long payerUserIdLong) {
    }

    private record SubmitPreparation(String examOrderNo, BillingPort.PaymentCreateRequest payRequest) {
    }
}
