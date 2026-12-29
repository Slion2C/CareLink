package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.discharge.DischargeModels.CancelDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.DischargeProcess;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.BillingPort.PayOrderStatusView;
import com.carelink.inpatient.application.port.BillingPort.RefundRequest;
import com.carelink.inpatient.application.port.BillingPort.RefundView;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class DischargeRefundRecoveryService {

    static final List<String> DISCHARGE_TASK_TITLES = List.of(
            "出院宣教", "出院护理交接与物品清点", "出院带药与复诊提醒核对");

    final InpatientEncounterRepository encounterRepository;
    final InpatientDischargeMapper dischargeMapper;
    final InpatientChargeItemMapper chargeMapper;
    final WardRepository wardRepository;
    final BedAssignmentMapper assignmentMapper;
    final BillingPort billingPort;
    final InsuranceSplitService insuranceSplit;
    final IdempotencyGuard idempotencyGuard;
    final ObjectMapper objectMapper;
    final SqlSession sqlSession;
    final Clock clock;
    final TransactionTemplate transactionTemplate;
    final ExecutionTaskMapper taskMapper;
    private CompensationEnqueuer compensationEnqueuer;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();

    public DischargeRefundRecoveryService(
            InpatientEncounterRepository encounterRepository,
            InpatientDischargeMapper dischargeMapper,
            InpatientChargeItemMapper chargeMapper,
            WardRepository wardRepository,
            BedAssignmentMapper assignmentMapper,
            BillingPort billingPort,
            InsuranceSplitService insuranceSplit,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            ExecutionTaskMapper taskMapper
    ) {
        this.encounterRepository = encounterRepository;
        this.dischargeMapper = dischargeMapper;
        this.chargeMapper = chargeMapper;
        this.wardRepository = wardRepository;
        this.assignmentMapper = assignmentMapper;
        this.billingPort = billingPort;
        this.insuranceSplit = insuranceSplit;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.taskMapper = taskMapper;
    }

    @Autowired(required = false)
    public void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }

    private StaffPort staffPort;

    @Autowired(required = false)
    public void setStaffPort(StaffPort staffPort) {
        this.staffPort = staffPort;
    }

    @Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
    }

    public DischargeProcess cancel(String dischargeId, String idempotencyKey, CancelDischargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        CancelDischargeRequest body = request == null ? new CancelDischargeRequest(null, null) : request;
        DischargeRules.requireReason(body.reason());
        DischargeRules.requireVersion(body.version());
        InpatientDischargeEntity discharge = requireDischarge(dischargeId);
        InpatientEncounterEntity encounter = requireEncounter(text(discharge.getEncounterId()));
        assertWard(actor, encounter);
        return idempotencyGuard.execute(actor.userId(), "discharge.cancel:" + discharge.getId(), idempotencyKey, json(body), () -> {
            InpatientDischargeEntity current = dischargeMapper.selectById(discharge.getId());
            if (current == null) {
                throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
            }
            if (DischargeRules.COMPLETED.equals(current.getStatus()) || DischargeRules.CANCELLED.equals(current.getStatus())) {
                throw new DomainExceptions.StateConflictException("已完成或已取消的出院流程不能再取消");
            }
            if (current.getSettlementNo() != null && !current.getSettlementNo().isBlank()
                    && DischargeRules.SETTLING.equals(current.getSettlementStatus())
                    && (current.getPayOrderNo() == null || current.getPayOrderNo().isBlank())) {
                throw new DomainExceptions.StateConflictException("结算批次建单处理中，请先通过原批次核实或完成建单");
            }
            return cancelOutsideTransaction(discharge.getId(), actor, body);
        });
    }

    public boolean recoverRefund(long dischargeId, long actorId, String reason) {
        InpatientDischargeEntity current = dischargeMapper.selectById(dischargeId);
        if (current == null || DischargeRules.CANCELLED.equals(current.getStatus())) {
            return true;
        }
        if (current.getPayOrderNo() == null || current.getPayOrderNo().isBlank()) {
            return false;
        }
        AuthenticatedActor system = new AuthenticatedActor(
                Long.toString(actorId), "system-compensation",
                Set.of(RoleCode.ADMIN), Set.of(), null, "SYSTEM");
        PayOrderStatusView payment = callBilling(() -> billingPort.queryPayOrder(current.getPayOrderNo()));
        if (payment == null || payment.status() == null) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用");
        }
        if (!"PAID".equals(payment.status()) && !"REFUNDED".equals(payment.status())) {
            throw new DomainExceptions.StateConflictException("缴费单状态不允许撤销出院");
        }
        BigDecimal expected = current.getSettlementAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(current.getSettlementAmount());
        String safeReason = reason == null || reason.isBlank() ? "撤销出院退款" : reason.trim();
        RefundView refund = callBilling(() -> billingPort.refundPayOrder(new RefundRequest(
                current.getPayOrderNo(),
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT,
                current.getSettlementNo(),
                BillingPort.REFUND_REASON_INPATIENT_CANCEL,
                safeReason
        ), IdempotencyKeys.fit("refund:" + current.getPayOrderNo())));
        if (refund == null || !"SUCCESS".equals(refund.status()) || refund.refundAmount() == null
                || refund.refundAmount().compareTo(expected) != 0) {
            throw new DomainExceptions.ExternalServiceException("退款结果未确认");
        }
        transactionTemplate.execute(status -> finalizeRefundLocked(dischargeId, system, safeReason));
        return true;
    }

    DischargeProcess cancelOutsideTransaction(long dischargeId, AuthenticatedActor actor, CancelDischargeRequest body) {
        InpatientDischargeEntity current = dischargeMapper.selectById(dischargeId);
        if (current == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        if (current.getSettlementNo() != null && !current.getSettlementNo().isBlank()
                && DischargeRules.SETTLING.equals(current.getSettlementStatus())
                && (current.getPayOrderNo() == null || current.getPayOrderNo().isBlank())) {
            throw new DomainExceptions.StateConflictException("结算批次建单处理中，请先通过原批次核实或完成建单");
        }
        if (current.getPayOrderNo() == null || current.getPayOrderNo().isBlank()) {
            return transactionTemplate.execute(status -> cancelUnpaidLocked(dischargeId, actor, body));
        }
        PayOrderStatusView payment = callBilling(() -> billingPort.queryPayOrder(current.getPayOrderNo()));
        if (payment == null || payment.status() == null) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用");
        }
        if ("PENDING_PAYMENT".equals(payment.status())) {
            throw new DomainExceptions.StateConflictException("缴费单尚未支付，不能撤销已建单的出院结算");
        }
        if (!"PAID".equals(payment.status()) && !"REFUNDED".equals(payment.status())) {
            throw new DomainExceptions.StateConflictException("缴费单状态不允许撤销出院");
        }
        transactionTemplate.executeWithoutResult(status -> markRefundPending(dischargeId, actor, body));
        BigDecimal expected = current.getSettlementAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(current.getSettlementAmount());
        RefundView refund = callBilling(() -> billingPort.refundPayOrder(new RefundRequest(
                current.getPayOrderNo(),
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT,
                current.getSettlementNo(),
                BillingPort.REFUND_REASON_INPATIENT_CANCEL,
                body.reason().trim()
        ), IdempotencyKeys.fit("refund:" + current.getPayOrderNo())));
        if (refund == null || !"SUCCESS".equals(refund.status()) || refund.refundAmount() == null
                || refund.refundAmount().compareTo(expected) != 0) {
            throw new DomainExceptions.ExternalServiceException("退款结果未确认");
        }
        return transactionTemplate.execute(status -> finalizeRefundLocked(dischargeId, actor, body.reason().trim()));
    }

    DischargeProcess cancelUnpaidLocked(long dischargeId, AuthenticatedActor actor, CancelDischargeRequest body) {
        sqlSession.clearCache();
        InpatientDischargeEntity peek = dischargeMapper.selectById(dischargeId);
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterRepository.selectById(peek.getEncounterId());
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        lockEncounter(peek.getEncounterId());
        InpatientDischargeEntity discharge = lockDischargeById(dischargeId);
        assertCancelVersion(discharge, body.version());
        long actorId = actorId(actor);
        LocalDateTime now = now();
        for (InpatientChargeItemEntity charge : chargeMapper.selectByEncounterForUpdate(discharge.getEncounterId())) {
            if (DischargeRules.SUBMITTED.equals(charge.getStatus())) {
                int updated = chargeMapper.update(null, new LambdaUpdateWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getId, charge.getId())
                        .eq(InpatientChargeItemEntity::getVersion, charge.getVersion())
                        .set(InpatientChargeItemEntity::getStatus, DischargeRules.UNBILLED)
                        .set(InpatientChargeItemEntity::getUpdatedBy, actorId)
                        .set(InpatientChargeItemEntity::getUpdatedAt, now)
                        .set(InpatientChargeItemEntity::getVersion, charge.getVersion() + 1)
                        .setSql("settlement_no = NULL, pay_order_no = NULL, submitted_at = NULL"));
                if (updated != 1) {
                    throw DomainExceptions.ConcurrencyConflictException.versionConflict("费用版本已变化");
                }
            }
        }
        discharge.setStatus(DischargeRules.CANCELLED);
        discharge.setSettlementStatus(DischargeRules.UNSETTLED);
        discharge.setCancelReason(body.reason().trim());
        discharge.setLastCancelReason(body.reason().trim());
        discharge.setLastCancelledAt(now);
        discharge.setLastCancelledBy(actorId);
        discharge.setUpdatedBy(actorId);
        touch(discharge);
        rollbackDischargeSideEffects(discharge.getEncounterId(), actorId);
        return toView(dischargeMapper.selectById(discharge.getId()));
    }

    void markRefundPending(long dischargeId, AuthenticatedActor actor, CancelDischargeRequest body) {
        sqlSession.clearCache();
        InpatientDischargeEntity peek = dischargeMapper.selectById(dischargeId);
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterRepository.selectById(peek.getEncounterId());
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        lockEncounter(peek.getEncounterId());
        InpatientDischargeEntity discharge = lockDischargeById(dischargeId);
        assertCancelVersion(discharge, body.version());
        long actorId = actorId(actor);
        for (InpatientChargeItemEntity charge : chargeMapper.selectByEncounterForUpdate(discharge.getEncounterId())) {
            if (discharge.getSettlementNo() != null
                    && discharge.getSettlementNo().equals(charge.getSettlementNo())
                    && (DischargeRules.SUBMITTED.equals(charge.getStatus()) || DischargeRules.SETTLED.equals(charge.getStatus()))) {
                charge.setStatus(DischargeRules.REFUND_PENDING);
                charge.setUpdatedBy(actorId);
                touch(charge);
            }
        }
        discharge.setUpdatedBy(actorId);
        touch(discharge);
        // 退款补偿与 REFUND_PENDING 标记同事务落单：退款调用失败/进程崩溃后
        // 由补偿扫描以同幂等键重试，不再靠人工重走撤销。
        if (compensationEnqueuer != null) {
            compensationEnqueuer.enqueueRefundDischarge(dischargeId, actorId, body.reason().trim());
        }
    }

    DischargeProcess finalizeRefundLocked(long dischargeId, AuthenticatedActor actor, String reason) {
        sqlSession.clearCache();
        InpatientDischargeEntity peek = dischargeMapper.selectById(dischargeId);
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterRepository.selectById(peek.getEncounterId());
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        lockEncounter(peek.getEncounterId());
        InpatientDischargeEntity discharge = lockDischargeById(dischargeId);
        long actorId = actorId(actor);
        for (InpatientChargeItemEntity charge : chargeMapper.selectByEncounterForUpdate(discharge.getEncounterId())) {
            if (discharge.getSettlementNo() != null && discharge.getSettlementNo().equals(charge.getSettlementNo())
                    && DischargeRules.REFUND_PENDING.equals(charge.getStatus())) {
                charge.setStatus(DischargeRules.VOID);
                charge.setVoidReason(reason);
                // 退款作废与 ChargeService 作废同口径：拆分列清零标 VOID 后落库，
                // 避免作废行残留自付/报销金额污染展示与汇总。
                insuranceSplit.applyVoid(charge);
                charge.setUpdatedBy(actorId);
                touch(charge);
            }
        }
        discharge.setStatus(DischargeRules.CANCELLED);
        discharge.setSettlementStatus(DischargeRules.UNSETTLED);
        discharge.setCancelReason(reason);
        discharge.setLastCancelReason(reason);
        discharge.setLastCancelledAt(now());
        discharge.setLastCancelledBy(actorId);
        discharge.setUpdatedBy(actorId);
        touch(discharge);
        rollbackDischargeSideEffects(discharge.getEncounterId(), actorId);
        return toView(dischargeMapper.selectById(discharge.getId()));
    }

    void rollbackDischargeSideEffects(long encounterId, long actorId) {
        if (taskMapper != null) {
            for (ExecutionTaskEntity task : taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                    .eq(ExecutionTaskEntity::getEncounterId, encounterId)
                    .isNull(ExecutionTaskEntity::getPlanId)
                    .in(ExecutionTaskEntity::getTitle, DISCHARGE_TASK_TITLES)
                    .in(ExecutionTaskEntity::getStatus, "PENDING", "ASSIGNED", "DELAYED"))) {
                task.setStatus("CANCELLED");
                task.setUpdatedBy(actorId);
                if (taskMapper.updateById(task) != 1) {
                    throw DomainExceptions.ConcurrencyConflictException.versionConflict("护理任务版本已变化");
                }
            }
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(encounterId);
        if (encounter != null && DischargeRules.PENDING_DISCHARGE.equals(encounter.getStatus())) {
            encounter.setStatus(DischargeRules.IN_HOSPITAL);
            encounter.setUpdatedBy(actorId);
            touch(encounter);
        }
    }

    void assertCancelVersion(InpatientDischargeEntity discharge, Integer version) {
        if (DischargeRules.COMPLETED.equals(discharge.getStatus()) || DischargeRules.CANCELLED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("已完成或已取消的出院流程不能再取消");
        }
        if (!Objects.equals(discharge.getVersion(), version)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("出院流程版本已变化");
        }
    }

    InpatientEncounterEntity requireEncounter(String encounterId) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(parse(encounterId, "住院编号"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    InpatientDischargeEntity requireDischarge(String dischargeId) {
        InpatientDischargeEntity discharge = dischargeMapper.selectById(parse(dischargeId, "出院编号"));
        if (discharge == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        return discharge;
    }

    InpatientEncounterEntity lockEncounter(long encounterId) {
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounterId)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    InpatientDischargeEntity lockDischarge(long encounterId) {
        return dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                .last("FOR UPDATE"));
    }

    InpatientDischargeEntity lockDischargeById(long dischargeId) {
        InpatientDischargeEntity discharge = dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getId, dischargeId)
                .last("FOR UPDATE"));
        if (discharge == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        return discharge;
    }

    void lockWard(long wardId) {
        wardRepository.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getId, wardId)
                .last("FOR UPDATE"));
    }

    <T> T callBilling(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (com.carelink.inpatient.domain.exception.InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用", ex);
        }
    }

    void assertWard(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        String wardCode = ward == null ? null : ward.getWardCode();
        ClinicalAccess.assertWardOrResponsible(
                actor, encounter, wardCode, staffPort, "无权访问该病区的出院流程");
    }

    /** 出院流程只读入口（查询）：护士病区级读放行，发起/完成写仍走 assertWard。 */
    void assertWardRead(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        String wardCode = ward == null ? null : ward.getWardCode();
        ClinicalAccess.assertWardReadOrResponsible(
                actor, encounter, wardCode, staffPort, "无权访问该病区的出院流程");
    }

    DischargeProcess toView(InpatientDischargeEntity row) {
        return new DischargeProcess(
                text(row.getId()),
                row.getDischargeNo(),
                text(row.getEncounterId()),
                row.getStatus(),
                row.getPlannedDischargeDate(),
                text(row.getInitiatedBy()),
                toOffset(row.getInitiatedAt()),
                text(row.getDischargeSummaryRecordId()),
                row.getSettlementNo(),
                row.getPayOrderNo(),
                text(row.getPayerUserId()),
                row.getSettlementAmount(),
                row.getSettlementStatus(),
                toOffset(row.getCompletedAt()),
                row.getCancelReason(),
                row.getDischargeType(),
                row.getDebtWarning() != null && row.getDebtWarning() != 0,
                row.getDrgHint(),
                row.getFollowUpOwner(),
                row.getFollowUpPhone(),
                row.getConsentDocRef(),
                row.getVersion()
        );
    }

    OffsetDateTime toOffset(LocalDateTime value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    long actorId(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("操作者编号必须为数字");
        }
    }

    long parse(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "必须为数字");
        }
    }

    String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    void touch(InpatientDischargeEntity row) {
        if (dischargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("出院流程版本已变化");
        }
    }

    void touch(InpatientChargeItemEntity row) {
        if (chargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("费用版本已变化");
        }
    }

    void touch(InpatientEncounterEntity row) {
        if (encounterRepository.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录版本已变化");
        }
    }


    void touch(BedAssignmentEntity row) {
        if (assignmentMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("占床版本已变化");
        }
    }
}
