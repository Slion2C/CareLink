package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.discharge.DischargeModels.CancelDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.CompleteDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.DischargeProcess;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.discharge.DischargeModels.InitiateDischargeRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PayOrderStatusView;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.RefundRequest;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.RefundView;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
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

@Service
public class DischargeService {

    private final InpatientEncounterMapper encounterMapper;
    private final InpatientDischargeMapper dischargeMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final InpatientOrderMapper orderMapper;
    private final EmrRecordMapper emrRecordMapper;
    private final WardMapper wardMapper;
    private final BedMapper bedMapper;
    private final BedAssignmentMapper assignmentMapper;
    private final BillingPort billingPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public DischargeService(
            InpatientEncounterMapper encounterMapper,
            InpatientDischargeMapper dischargeMapper,
            InpatientChargeItemMapper chargeMapper,
            InpatientOrderMapper orderMapper,
            EmrRecordMapper emrRecordMapper,
            WardMapper wardMapper,
            BedMapper bedMapper,
            BedAssignmentMapper assignmentMapper,
            BillingPort billingPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.encounterMapper = encounterMapper;
        this.dischargeMapper = dischargeMapper;
        this.chargeMapper = chargeMapper;
        this.orderMapper = orderMapper;
        this.emrRecordMapper = emrRecordMapper;
        this.wardMapper = wardMapper;
        this.bedMapper = bedMapper;
        this.assignmentMapper = assignmentMapper;
        this.billingPort = billingPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public DischargeProcess initiate(String encounterId, String idempotencyKey, InitiateDischargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        InitiateDischargeRequest body = request == null ? new InitiateDischargeRequest(null, null) : request;
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        return idempotencyGuard.execute(actor.userId(), "discharge.initiate", idempotencyKey, json(body), () -> {
            InpatientEncounterEntity current = encounterMapper.selectById(encounter.getId());
            if (current == null) {
                throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
            }
            if (!DischargeRules.IN_HOSPITAL.equals(current.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有在院患者可以发起出院");
            }
            return transactionTemplate.execute(status -> initiateLocked(encounter.getId(), actor, body));
        });
    }

    public DischargeProcess get(String dischargeId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        InpatientDischargeEntity discharge = requireDischarge(dischargeId);
        InpatientEncounterEntity encounter = requireEncounter(text(discharge.getEncounterId()));
        assertWard(actor, encounter);
        return toView(discharge);
    }

    public DischargeProcess getByEncounter(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        InpatientDischargeEntity discharge = dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounter.getId()));
        return discharge == null ? null : toView(discharge);
    }

    public DischargeProcess complete(String dischargeId, String idempotencyKey, CompleteDischargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        CompleteDischargeRequest body = request == null ? new CompleteDischargeRequest(null, null) : request;
        InpatientDischargeEntity discharge = requireDischarge(dischargeId);
        InpatientEncounterEntity encounter = requireEncounter(text(discharge.getEncounterId()));
        assertWard(actor, encounter);
        if (body.settlementNo() != null && !body.settlementNo().isBlank()
                && !body.settlementNo().equals(discharge.getSettlementNo())) {
            throw new DomainExceptions.StateConflictException("结算批次与出院流程不一致");
        }
        return idempotencyGuard.execute(actor.userId(), "discharge.complete", idempotencyKey, json(body), () -> {
            InpatientDischargeEntity current = dischargeMapper.selectById(discharge.getId());
            InpatientEncounterEntity currentEncounter = encounterMapper.selectById(current.getEncounterId());
            BigDecimal amount = current.getSettlementAmount() == null
                    ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(current.getSettlementAmount());
            boolean positive = amount.signum() > 0
                    || (current.getPayOrderNo() != null && !current.getPayOrderNo().isBlank());
            PayOrderStatusView payment = null;
            if (positive) {
                if (current.getSettlementNo() == null || current.getSettlementNo().isBlank()
                        || current.getPayOrderNo() == null || current.getPayOrderNo().isBlank()) {
                    throw new DomainExceptions.StateConflictException("非零结算必须已有批次号和缴费单号");
                }
                payment = callBilling(() -> billingPort.queryPayOrder(current.getPayOrderNo()));
                if (payment == null) {
                    throw new DomainExceptions.StateConflictException("公共缴费实付复核未通过，不能完成出院");
                }
                assertPaid(payment, currentEncounter, current);
            } else if (amount.signum() != 0
                    || current.getSettlementNo() == null || current.getSettlementNo().isBlank()
                    || !DischargeRules.SETTLED.equals(current.getSettlementStatus())
                    || (current.getPayOrderNo() != null && !current.getPayOrderNo().isBlank())) {
                throw new DomainExceptions.StateConflictException("零费用出院尚未结清");
            }
            PayOrderStatusView checked = payment;
            return transactionTemplate.execute(tx -> completeLocked(current.getId(), actor, checked));
        });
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
        return idempotencyGuard.execute(actor.userId(), "discharge.cancel", idempotencyKey, json(body), () -> {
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

    private DischargeProcess initiateLocked(long encounterId, AuthenticatedActor actor, InitiateDischargeRequest body) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterMapper.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        InpatientEncounterEntity encounter = lockEncounter(encounterId);
        if (!DischargeRules.IN_HOSPITAL.equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以发起出院");
        }
        InpatientDischargeEntity existing = lockDischarge(encounterId);
        if (existing != null) {
            throw new DomainExceptions.StateConflictException("该住院已有出院流程");
        }
        LocalDateTime now = now();
        InpatientDischargeEntity row = new InpatientDischargeEntity();
        row.setVersion(0);
        row.setDischargeNo("DC" + IdWorker.getIdStr());
        row.setEncounterId(encounterId);
        row.setStatus(DischargeRules.PLANNED);
        row.setPlannedDischargeDate(body.plannedDischargeDate());
        row.setInitiatedBy(actorId(actor));
        row.setInitiatedAt(now);
        row.setSettlementStatus(DischargeRules.UNSETTLED);
        row.setDischargeType("IMPROVED");
        row.setDebtWarning(0);
        row.setCreatedBy(actorId(actor));
        row.setUpdatedBy(actorId(actor));
        PersistenceFailures.call(() -> {
            dischargeMapper.insert(row);
            return null;
        }, "该住院已有出院流程");
        return toView(row);
    }

    private DischargeProcess completeLocked(long dischargeId, AuthenticatedActor actor, PayOrderStatusView payment) {
        sqlSession.clearCache();
        InpatientDischargeEntity located = dischargeMapper.selectById(dischargeId);
        if (located == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterMapper.selectById(located.getEncounterId());
        Long previewBedId = preview == null ? null : preview.getBedId();
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        InpatientEncounterEntity encounter = lockEncounter(located.getEncounterId());
        InpatientDischargeEntity discharge = lockDischargeById(dischargeId);
        if (DischargeRules.COMPLETED.equals(discharge.getStatus()) || DischargeRules.CANCELLED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("出院流程已结束");
        }
        LocalDateTime now = now();
        long actorId = actorId(actor);
        List<BedAssignmentEntity> assignments = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounter.getId())
                .in(BedAssignmentEntity::getStatus, "ACTIVE", "RESERVED")
                .last("FOR UPDATE"));
        if ((previewBedId != null || encounter.getBedId() != null)
                && (encounter.getBedId() == null || assignments.isEmpty())) {
            throw new DomainExceptions.StateConflictException("占床状态已变化，不能完成出院");
        }
        for (BedAssignmentEntity assignment : assignments) {
            if (!"ACTIVE".equals(assignment.getStatus()) && !"RESERVED".equals(assignment.getStatus())) {
                continue;
            }
            assignment.setStatus("RELEASED");
            assignment.setEndedAt(now);
            assignment.setEndedBy(actorId);
            assignment.setUpdatedBy(actorId);
            touch(assignment);
        }
        if (encounter.getBedId() != null) {
            lockBed(encounter.getBedId());
            BedEntity bed = bedMapper.selectById(encounter.getBedId());
            int updated = bedMapper.update(null, new LambdaUpdateWrapper<BedEntity>()
                    .eq(BedEntity::getId, bed.getId())
                    .eq(BedEntity::getVersion, bed.getVersion())
                    .set(BedEntity::getStatus, "CLEANING")
                    .set(BedEntity::getCleaningUntil, now.plusMinutes(30))
                    .set(BedEntity::getUpdatedBy, actorId)
                    .set(BedEntity::getUpdatedAt, now)
                    .set(BedEntity::getVersion, bed.getVersion() + 1)
                    .setSql("current_encounter_id = NULL"));
            if (updated != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位版本已变化");
            }
        }
        List<InpatientChargeItemEntity> charges = chargeMapper.selectByEncounterForUpdate(encounter.getId());
        for (InpatientChargeItemEntity charge : charges) {
            if (DischargeRules.UNBILLED.equals(charge.getStatus()) || DischargeRules.REFUND_PENDING.equals(charge.getStatus())) {
                throw new DomainExceptions.StateConflictException("仍有未结算或退款处理中的费用，不能完成出院");
            }
        }
        EmrRecordEntity summary = latestDischargeSummary(encounter.getId());
        if (summary == null) {
            throw new DomainExceptions.StateConflictException("完成出院前必须有已签名或已归档的出院小结");
        }
        Long openOrders = orderMapper.selectCount(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, encounter.getId())
                .in(InpatientOrderEntity::getStatus, "PENDING_VERIFY", "ACTIVE"));
        if (openOrders != null && openOrders > 0) {
            throw new DomainExceptions.StateConflictException("存在未停止的住院医嘱，不能完成出院");
        }
        BigDecimal settlementAmount = discharge.getSettlementAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(discharge.getSettlementAmount());
        boolean zero = settlementAmount.signum() == 0
                && (discharge.getPayOrderNo() == null || discharge.getPayOrderNo().isBlank());
        if (zero) {
            if (!DischargeRules.SETTLED.equals(discharge.getSettlementStatus())) {
                throw new DomainExceptions.StateConflictException("零费用出院必须已标记结清");
            }
            for (InpatientChargeItemEntity charge : charges) {
                if (DischargeRules.SUBMITTED.equals(charge.getStatus())) {
                    throw new DomainExceptions.StateConflictException("零费用出院仍有已提交未结清的费用");
                }
            }
        } else {
            BigDecimal submitted = BigDecimal.ZERO.setScale(2);
            for (InpatientChargeItemEntity charge : charges) {
                if (discharge.getSettlementNo() != null
                        && discharge.getSettlementNo().equals(charge.getSettlementNo())
                        && DischargeRules.SUBMITTED.equals(charge.getStatus())
                        && charge.getAmount() != null) {
                    submitted = submitted.add(DischargeRules.money(charge.getAmount()));
                }
            }
            if (submitted.compareTo(settlementAmount) != 0) {
                throw new DomainExceptions.StateConflictException("已提交费用合计与结算金额不一致");
            }
            if (payment != null && payment.amount() != null && DischargeRules.money(payment.amount()).compareTo(settlementAmount) != 0) {
                throw new DomainExceptions.StateConflictException("缴费单金额与结算金额不一致");
            }
        }
        for (InpatientChargeItemEntity charge : charges) {
            if (discharge.getSettlementNo() != null
                    && discharge.getSettlementNo().equals(charge.getSettlementNo())
                    && DischargeRules.SUBMITTED.equals(charge.getStatus())) {
                charge.setStatus(DischargeRules.SETTLED);
                charge.setSettledAt(now);
                charge.setUpdatedBy(actorId);
                touch(charge);
            }
        }
        encounter.setStatus(DischargeRules.DISCHARGED);
        encounter.setDischargeTime(now);
        encounter.setUpdatedBy(actorId);
        touch(encounter);
        discharge.setStatus(DischargeRules.COMPLETED);
        discharge.setSettlementStatus(DischargeRules.SETTLED);
        discharge.setCompletedBy(actorId);
        discharge.setCompletedAt(now);
        discharge.setSettledAt(now);
        discharge.setDischargeSummaryRecordId(summary.getId());
        discharge.setUpdatedBy(actorId);
        touch(discharge);
        return toView(dischargeMapper.selectById(discharge.getId()));
    }

    private DischargeProcess cancelOutsideTransaction(long dischargeId, AuthenticatedActor actor, CancelDischargeRequest body) {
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

    private DischargeProcess cancelUnpaidLocked(long dischargeId, AuthenticatedActor actor, CancelDischargeRequest body) {
        sqlSession.clearCache();
        InpatientDischargeEntity peek = dischargeMapper.selectById(dischargeId);
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterMapper.selectById(peek.getEncounterId());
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
        discharge.setUpdatedBy(actorId);
        touch(discharge);
        return toView(dischargeMapper.selectById(discharge.getId()));
    }

    private void markRefundPending(long dischargeId, AuthenticatedActor actor, CancelDischargeRequest body) {
        sqlSession.clearCache();
        InpatientDischargeEntity peek = dischargeMapper.selectById(dischargeId);
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterMapper.selectById(peek.getEncounterId());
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
    }

    private DischargeProcess finalizeRefundLocked(long dischargeId, AuthenticatedActor actor, String reason) {
        sqlSession.clearCache();
        InpatientDischargeEntity peek = dischargeMapper.selectById(dischargeId);
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterMapper.selectById(peek.getEncounterId());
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
                charge.setUpdatedBy(actorId);
                touch(charge);
            }
        }
        discharge.setStatus(DischargeRules.CANCELLED);
        discharge.setSettlementStatus(DischargeRules.UNSETTLED);
        discharge.setCancelReason(reason);
        discharge.setUpdatedBy(actorId);
        touch(discharge);
        return toView(dischargeMapper.selectById(discharge.getId()));
    }

    private void assertPaid(PayOrderStatusView payment, InpatientEncounterEntity encounter, InpatientDischargeEntity discharge) {
        BigDecimal expected = discharge.getSettlementAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(discharge.getSettlementAmount());
        if (!BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT.equals(payment.bizType())
                || !Objects.equals(payment.bizOrderNo(), discharge.getSettlementNo())
                || !Objects.equals(payment.patientId(), text(encounter.getPatientId()))
                || payment.amount() == null
                || DischargeRules.money(payment.amount()).compareTo(expected) != 0
                || payment.paidAmount() == null
                || DischargeRules.money(payment.paidAmount()).compareTo(expected) != 0
                || !"PAID".equals(payment.status())) {
            throw new DomainExceptions.StateConflictException("公共缴费实付复核未通过，不能完成出院");
        }
    }

    private void assertCancelVersion(InpatientDischargeEntity discharge, Integer version) {
        if (DischargeRules.COMPLETED.equals(discharge.getStatus()) || DischargeRules.CANCELLED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("已完成或已取消的出院流程不能再取消");
        }
        if (!Objects.equals(discharge.getVersion(), version)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("出院流程版本已变化");
        }
    }

    private EmrRecordEntity latestDischargeSummary(long encounterId) {
        List<EmrRecordEntity> rows = emrRecordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getEncounterId, encounterId)
                .eq(EmrRecordEntity::getRecordType, "DISCHARGE")
                .in(EmrRecordEntity::getStatus, "SIGNED", "ARCHIVED")
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private InpatientEncounterEntity requireEncounter(String encounterId) {
        InpatientEncounterEntity encounter = encounterMapper.selectById(parse(encounterId, "住院编号"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientDischargeEntity requireDischarge(String dischargeId) {
        InpatientDischargeEntity discharge = dischargeMapper.selectById(parse(dischargeId, "出院编号"));
        if (discharge == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        return discharge;
    }

    private InpatientEncounterEntity lockEncounter(long encounterId) {
        InpatientEncounterEntity encounter = encounterMapper.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounterId)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientDischargeEntity lockDischarge(long encounterId) {
        return dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                .last("FOR UPDATE"));
    }

    private InpatientDischargeEntity lockDischargeById(long dischargeId) {
        InpatientDischargeEntity discharge = dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getId, dischargeId)
                .last("FOR UPDATE"));
        if (discharge == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        return discharge;
    }

    private void lockWard(long wardId) {
        wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getId, wardId)
                .last("FOR UPDATE"));
    }

    private <T> T callBilling(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (com.carelink.inpatient.domain.exception.InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用", ex);
        }
    }

    private BedEntity lockBed(long bedId) {
        BedEntity bed = bedMapper.selectOne(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getId, bedId)
                .last("FOR UPDATE"));
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        return bed;
    }

    private void assertWard(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardMapper.selectById(encounter.getWardId());
        String wardCode = ward == null ? null : ward.getWardCode();
        String wardId = encounter.getWardId() == null ? null : Long.toString(encounter.getWardId());
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if ((wardCode != null && actor.canAccessWard(wardCode)) || (wardId != null && actor.canAccessWard(wardId))) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区的出院流程");
    }

    private void touch(InpatientDischargeEntity row) {
        if (dischargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("出院流程版本已变化");
        }
    }

    private void touch(InpatientChargeItemEntity row) {
        if (chargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("费用版本已变化");
        }
    }

    private void touch(InpatientEncounterEntity row) {
        if (encounterMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录版本已变化");
        }
    }

    private void touch(BedEntity row) {
        if (bedMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位版本已变化");
        }
    }

    private void touch(BedAssignmentEntity row) {
        if (assignmentMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("占床版本已变化");
        }
    }

    private DischargeProcess toView(InpatientDischargeEntity row) {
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

    private OffsetDateTime toOffset(LocalDateTime value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private long actorId(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("操作者编号必须为数字");
        }
    }

    private long parse(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "必须为数字");
        }
    }

    private String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }
}
