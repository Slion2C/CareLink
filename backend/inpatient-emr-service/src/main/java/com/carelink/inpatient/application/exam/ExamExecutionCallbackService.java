package com.carelink.inpatient.application.exam;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.exam.ExamModels.ExamCheckInView;
import com.carelink.inpatient.application.exam.ExamModels.ExamExecutionRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamRequestView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamCheckInEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamCheckInMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Service
public class ExamExecutionCallbackService {

    private static final Logger log = LoggerFactory.getLogger(ExamExecutionCallbackService.class);

    private final ExamDomainSupport support;
    private final ExamOrderMapper orderMapper;
    private final ExamRequestMapper requestMapper;
    private final ExamCheckInMapper checkInMapper;
    private final LiExamPort liExamPort;
    private final IdempotencyGuard idempotencyGuard;
    private final TransactionTemplate transactionTemplate;

    public ExamExecutionCallbackService(ExamDomainSupport support) {
        this.support = support;
        this.orderMapper = support.orderMapper;
        this.requestMapper = support.requestMapper;
        this.checkInMapper = support.checkInMapper;
        this.liExamPort = support.liExamPort;
        this.idempotencyGuard = support.idempotencyGuard;
        this.transactionTemplate = support.transactionTemplate;
    }

    public ExamCheckInView checkInExamRequest(String examRequestId, String idempotencyKey) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long requestId = ClinicalIds.parsePositiveId(examRequestId, "检查分项编号");
        String body = "SH-CHK-01|" + requestId;
        return idempotencyGuard.execute(actor.userId(), "SH-CHK-01:" + requestId, idempotencyKey, body, () -> {
            ExamRequestEntity preRequest = requestMapper.selectById(requestId);
            if (preRequest == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
            }
            ExamOrderEntity preOrder = orderMapper.selectById(preRequest.getExamOrderId());
            if (preOrder == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
            }
            Long operatorDoctorId = support.authorizeCheckIn(actor, preOrder);
            return transactionTemplate.execute(status -> checkInInTx(requestId, preOrder.getId(), operatorDoctorId));
        });
    }

    private ExamCheckInView checkInInTx(long requestId, long orderId, Long operatorDoctorId) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null || !ExamDomainSupport.orderIdEquals(request.getExamOrderId(), orderId)) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        if (!"PAID".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请未支付，不能签到");
        }
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能签到");
        }
        if (!"PAID".equals(request.getExamState())) {
            throw new DomainExceptions.StateConflictException("当前分项状态不可签到");
        }
        LocalDateTime now = support.now();
        ExamCheckInEntity checkIn = new ExamCheckInEntity();
        checkIn.setRegistrationId(order.getRegistrationId());
        checkIn.setExamOrderId(order.getId());
        checkIn.setExamRequestId(request.getId());
        checkIn.setPatientId(order.getPatientId());
        checkIn.setCheckInStatus("CHECKED_IN");
        checkIn.setCheckedInAt(now);
        checkIn.setOperatorDoctorId(operatorDoctorId);
        try {
            checkInMapper.insert(checkIn);
        } catch (DuplicateKeyException ex) {
            throw new DomainExceptions.StateConflictException("该检查分项已签到");
        }
        int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
        int updated = requestMapper.update(null, new LambdaUpdateWrapper<ExamRequestEntity>()
                .eq(ExamRequestEntity::getId, requestId)
                .eq(ExamRequestEntity::getVersion, requestVersion)
                .set(ExamRequestEntity::getExamState, "CHECKED_IN")
                .set(ExamRequestEntity::getCheckInStatus, "CHECKED_IN")
                .set(ExamRequestEntity::getVersion, requestVersion + 1)
                .set(ExamRequestEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
        }
        return new ExamCheckInView(
                Long.toString(requestId),
                Long.toString(order.getRegistrationId()),
                "CHECKED_IN",
                ExamDomainSupport.toOffset(now),
                order.getPayStatus(),
                "CHECKED_IN"
        );
    }

    public ExamCheckInView internalGetCheckIn(String examRequestId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        ExamDomainSupport.requireInternalScope(actor, Set.of(ExamDomainSupport.SCOPE_SHEN_EXAM_READ, ExamDomainSupport.SCOPE_INPATIENT_EMR_READ));
        long requestId = ClinicalIds.parsePositiveId(examRequestId, "检查分项编号");
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        ExamOrderEntity order = orderMapper.selectById(request.getExamOrderId());
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        ExamCheckInEntity checkIn = checkInMapper.selectOne(new LambdaQueryWrapper<ExamCheckInEntity>()
                .eq(ExamCheckInEntity::getExamRequestId, requestId));
        if (checkIn == null) {
            return new ExamCheckInView(
                    Long.toString(requestId),
                    Long.toString(order.getRegistrationId()),
                    "NOT_CHECKED_IN",
                    null,
                    order.getPayStatus(),
                    request.getExamState()
            );
        }
        return new ExamCheckInView(
                Long.toString(requestId),
                Long.toString(checkIn.getRegistrationId()),
                checkIn.getCheckInStatus(),
                ExamDomainSupport.toOffset(checkIn.getCheckedInAt()),
                order.getPayStatus(),
                request.getExamState()
        );
    }

    // ---------------------------------------------------------------------
    // SH-EXAM-05 李组回写执行与结果
    // ---------------------------------------------------------------------

    public ExamRequestView internalExecution(
            String examRequestId,
            String idempotencyKey,
            ExamExecutionRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireActor();
        ExamDomainSupport.requireInternalScope(actor, Set.of(ExamDomainSupport.SCOPE_SHEN_EXAM_WRITE));
        long requestId = ClinicalIds.parsePositiveId(examRequestId, "检查分项编号");
        String body = support.idempotentBody("SH-EXAM-05|" + requestId, command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-05:" + requestId, idempotencyKey, body, () -> {
            ValidatedExecution valid = validateExecution(command);
            ExamRequestEntity preRequest = requestMapper.selectById(requestId);
            if (preRequest == null) {
                throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
            }
            long orderId = preRequest.getExamOrderId();
            ExecutionResult result = transactionTemplate.execute(status -> applyExecutionInTx(requestId, orderId, valid));
            if (result != null && result.allDone()) {
                String adviceStatus = resolveAdviceStatus(result.orderId(), actor);
                updateAdviceStatus(result.orderId(), adviceStatus);
            }
            return support.readRequestView(requestId);
        });
    }

    private ExecutionResult applyExecutionInTx(long requestId, long orderId, ValidatedExecution valid) {
        ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("检查申请不存在");
        }
        if (!"NONE".equals(order.getCancelState())) {
            throw new DomainExceptions.StateConflictException("检查申请撤销中或已取消，不能回写执行");
        }
        if (!"PAID".equals(order.getPayStatus())) {
            throw new DomainExceptions.StateConflictException("检查申请未支付，不能回写执行");
        }
        ExamRequestEntity request = requestMapper.selectById(requestId);
        if (request == null || !ExamDomainSupport.orderIdEquals(request.getExamOrderId(), orderId)) {
            throw new DomainExceptions.ResourceNotFoundException("检查分项不存在");
        }
        if (!"CHECKED_IN".equals(request.getCheckInStatus())) {
            throw new DomainExceptions.StateConflictException("检查分项尚未签到，不能回写执行");
        }
        String currentState = request.getExamState();
        if (ExamDomainSupport.EXECUTION_FORBIDDEN_PRECONDITIONS.contains(currentState) || !allowedTransition(currentState, valid.examState())) {
            throw new DomainExceptions.StateConflictException(
                    "非法执行状态转换: " + currentState + " -> " + valid.examState());
        }
        LocalDateTime now = support.now();
        int requestVersion = request.getVersion() == null ? 0 : request.getVersion();
        LambdaUpdateWrapper<ExamRequestEntity> update = new LambdaUpdateWrapper<ExamRequestEntity>()
                .eq(ExamRequestEntity::getId, requestId)
                .eq(ExamRequestEntity::getVersion, requestVersion)
                .set(ExamRequestEntity::getExamState, valid.examState())
                .set(ExamRequestEntity::getVersion, requestVersion + 1)
                .set(ExamRequestEntity::getUpdatedAt, now);
        if (valid.equipmentId() != null) {
            update.set(ExamRequestEntity::getEquipmentId, valid.equipmentId());
        }
        if (valid.assignReason() != null) {
            update.set(ExamRequestEntity::getAssignReason, valid.assignReason());
        }
        if (valid.examResult() != null) {
            update.set(ExamRequestEntity::getExamResult, valid.examResult());
        }
        if (valid.resultFileId() != null) {
            update.set(ExamRequestEntity::getResultFileId, valid.resultFileId());
        }
        if (valid.finishTime() != null) {
            update.set(ExamRequestEntity::getFinishTime, valid.finishTime());
        }
        if (valid.executorDoctorId() != null) {
            update.set(ExamRequestEntity::getExecutorDoctorId, valid.executorDoctorId());
        }
        int updated = requestMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查分项已被并发修改");
        }
        List<ExamRequestEntity> requests = support.loadRequests(orderId);
        boolean allDone = !requests.isEmpty()
                && requests.stream().allMatch(row -> "DONE".equals(row.getExamState()));
        if (allDone && !Integer.valueOf(1).equals(order.getAllDone())) {
            int orderVersion = order.getVersion() == null ? 0 : order.getVersion();
            int orderUpdated = orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                    .eq(ExamOrderEntity::getId, orderId)
                    .eq(ExamOrderEntity::getVersion, orderVersion)
                    .set(ExamOrderEntity::getAllDone, 1)
                    .set(ExamOrderEntity::getVersion, orderVersion + 1)
                    .set(ExamOrderEntity::getUpdatedAt, now));
            if (orderUpdated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("检查申请已被并发修改");
            }
        }
        return new ExecutionResult(orderId, allDone);
    }

    /**
     * 读时自愈刷新与拉取：当检查单已全部完成（allDone=1）时，按当前临床操作人上下文
     * 签发 Grant 重新读取 LI-AI-01（只读已有建议，绝不重开单）；若返回 READY 则返回
     * 建议正文并在本地尚未 READY 时落库更新，异常或非 READY 时保留原状态且不阻断读取。
     */
    LiExamPort.LiDiagnosisAdvice fetchAndSyncAdviceIfAllDone(ExamOrderEntity order, AuthenticatedActor actor) {
        if (order == null
                || !Integer.valueOf(1).equals(order.getAllDone())
                || !"NONE".equals(order.getCancelState())
                || order.getId() == null
                || order.getPatientId() == null
                || order.getRegistrationId() == null
                || actor == null
                || !canRefreshAdvice(actor)) {
            return null;
        }
        try {
            LiExamPort.ExamReadContext context = LiExamPort.ExamReadContext.of(
                    actor.userId(),
                    Long.toString(order.getPatientId()),
                    Long.toString(order.getRegistrationId()))
                    .withExamOrderId(Long.toString(order.getId()));
            LiExamPort.LiDiagnosisAdvice advice =
                    liExamPort.getDiagnosisAdvice(Long.toString(order.getId()), context);
            if (advice != null && "READY".equals(advice.status())) {
                if (!"READY".equals(order.getAdviceStatus())) {
                    updateAdviceStatus(order.getId(), "READY");
                }
                return advice;
            }
            return null;
        } catch (RuntimeException ex) {
            log.warn("读时刷新 LI-AI-01 失败，保留原状态 orderId={} adviceStatus={} error={}",
                    order.getId(), order.getAdviceStatus(), ex.getClass().getSimpleName());
            return null;
        }
    }

    private static boolean canRefreshAdvice(AuthenticatedActor actor) {
        if (actor.userId() == null || actor.userId().isBlank() || !actor.isStaff()) {
            return false;
        }
        if (actor.hasRole(RoleCode.PATIENT) || actor.hasRole(RoleCode.ADMIN)) {
            return false;
        }
        return actor.roles().stream().anyMatch(role -> role.isClinicalDoctor()
                || role == RoleCode.NURSE
                || role == RoleCode.HEAD_NURSE
                || role == RoleCode.QC_OFFICER);
    }

    private String resolveAdviceStatus(long orderId, AuthenticatedActor actor) {
        try {
            // 带操作人/患者/挂号上下文读诊断建议，joint 模式据此签发李组 Grant；
            // 查不到订单上下文时传空上下文降级（不签发），不阻断回写主流程。
            ExamOrderEntity order = orderMapper.selectById(orderId);
            LiExamPort.ExamReadContext context = order == null ? null
                    : LiExamPort.ExamReadContext.of(
                            actor.userId(),
                            Long.toString(order.getPatientId()),
                            Long.toString(order.getRegistrationId()))
                            .withExamOrderId(Long.toString(orderId));
            LiExamPort.LiDiagnosisAdvice advice =
                    liExamPort.getDiagnosisAdvice(Long.toString(orderId), context);
            if (advice != null && "READY".equals(advice.status())) {
                return "READY";
            }
            return "FAILED";
        } catch (RuntimeException ex) {
            log.warn("LI-AI-01 降级置 FAILED orderId={} error={}", orderId, ex.getClass().getSimpleName());
            return "FAILED";
        }
    }

    private void updateAdviceStatus(long orderId, String adviceStatus) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                ExamOrderEntity order = orderMapper.selectForUpdate(orderId);
                if (order == null) {
                    return;
                }
                orderMapper.update(null, new LambdaUpdateWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getId, orderId)
                        .set(ExamOrderEntity::getAdviceStatus, adviceStatus)
                        .set(ExamOrderEntity::getUpdatedAt, support.now()));
            });
        } catch (RuntimeException ex) {
            // AI 建议状态更新失败也必须保证 SH-EXAM-05 返回 200。
            log.warn("AI 建议状态更新失败 orderId={} adviceStatus={}", orderId, adviceStatus, ex);
        }
    }

    private ValidatedExecution validateExecution(ExamExecutionRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("执行回写请求不能为空");
        }
        String examState = ClinicalIds.requiredText(command.examState(), "examState");
        if (!ExamDomainSupport.EXECUTION_TARGET_STATES.contains(examState)) {
            throw new DomainExceptions.ValidationException("examState 必须为 ASSIGNED、EXECUTING 或 DONE");
        }
        Long equipmentId = ExamDomainSupport.optionalPositiveLong(command.equipmentId(), "equipmentId");
        String assignReason = ExamDomainSupport.optionalTrim(command.assignReason());
        if (assignReason != null && assignReason.length() > 500) {
            throw new DomainExceptions.ValidationException("assignReason 不能超过 500 字");
        }
        String examResult = command.examResult();
        Long resultFileId = ExamDomainSupport.optionalPositiveLong(command.resultFileId(), "resultFileId");
        LocalDateTime finishTime = ExamDomainSupport.parseFinishTime(command.finishTime());
        Long executorDoctorId = ExamDomainSupport.optionalPositiveLong(command.executorDoctorId(), "executorDoctorId");
        return new ValidatedExecution(
                examState,
                equipmentId,
                assignReason,
                examResult,
                resultFileId,
                finishTime,
                executorDoctorId
        );
    }

    private static boolean allowedTransition(String from, String to) {
        if (from == null) {
            return false;
        }
        return switch (from) {
            case "CHECKED_IN" -> "ASSIGNED".equals(to) || "EXECUTING".equals(to) || "DONE".equals(to);
            case "ASSIGNED" -> "EXECUTING".equals(to) || "DONE".equals(to);
            case "EXECUTING" -> "DONE".equals(to);
            default -> false;
        };
    }

    private record ValidatedExecution(
            String examState,
            Long equipmentId,
            String assignReason,
            String examResult,
            Long resultFileId,
            LocalDateTime finishTime,
            Long executorDoctorId
    ) {
    }

    private record ExecutionResult(long orderId, boolean allDone) {
    }
}
