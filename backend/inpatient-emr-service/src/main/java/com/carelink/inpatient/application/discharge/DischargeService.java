package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.discharge.DischargeModels.CancelDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.CompleteDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.DischargeProcess;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.discharge.DischargeModels.InitiateDischargeRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.BillingPort.PayOrderStatusView;
import com.carelink.inpatient.application.port.BillingPort.RefundRequest;
import com.carelink.inpatient.application.port.BillingPort.RefundView;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.application.port.WardRepository;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class DischargeService {

    private final InpatientEncounterRepository encounterRepository;
    private final InpatientDischargeMapper dischargeMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final InpatientOrderMapper orderMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final WardRepository wardRepository;
    private final BedRepository bedRepository;
    private final BedAssignmentMapper assignmentMapper;
    private final BillingPort billingPort;
    private final InsuranceSplitService insuranceSplit;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final OrderExecutionPlanMapper planMapper;
    private final ExecutionTaskMapper taskMapper;
    private CompensationEnqueuer compensationEnqueuer;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();

    /** 补偿落单（可选注入：手动构造的单测可缺省，生产由 Spring 注入）。 */
    @Autowired(required = false)
    public void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }


    /** 关键写操作审计（可选注入：手动构造的单测可缺省，生产由 Spring 注入；审计失败不阻断主流程）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
    }

    /** D-10 出院护理任务标题（plan_id 为空，靠标题识别取消/去重）。 */
    private static final List<String> DISCHARGE_TASK_TITLES = List.of(
            "出院宣教", "出院护理交接与物品清点", "出院带药与复诊提醒核对");

    @Autowired
    public DischargeService(
            InpatientEncounterRepository encounterRepository,
            InpatientDischargeMapper dischargeMapper,
            InpatientChargeItemMapper chargeMapper,
            InpatientOrderMapper orderMapper,
            EmrRecordRepository emrRecordRepository,
            WardRepository wardRepository,
            BedRepository bedRepository,
            BedAssignmentMapper assignmentMapper,
            BillingPort billingPort,
            InsuranceSplitService insuranceSplit,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            OrderExecutionPlanMapper planMapper,
            ExecutionTaskMapper taskMapper
    ) {
        this.encounterRepository = encounterRepository;
        this.dischargeMapper = dischargeMapper;
        this.chargeMapper = chargeMapper;
        this.orderMapper = orderMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.wardRepository = wardRepository;
        this.bedRepository = bedRepository;
        this.assignmentMapper = assignmentMapper;
        this.billingPort = billingPort;
        this.insuranceSplit = insuranceSplit;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.planMapper = planMapper;
        this.taskMapper = taskMapper;
    }

    /** 兼容既有单元测试直接构造（无计划/任务 mapper 时跳过停嘱计划取消与出院任务生成）。 */
    public DischargeService(
            InpatientEncounterRepository encounterRepository,
            InpatientDischargeMapper dischargeMapper,
            InpatientChargeItemMapper chargeMapper,
            InpatientOrderMapper orderMapper,
            EmrRecordRepository emrRecordRepository,
            WardRepository wardRepository,
            BedRepository bedRepository,
            BedAssignmentMapper assignmentMapper,
            BillingPort billingPort,
            InsuranceSplitService insuranceSplit,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this(encounterRepository, dischargeMapper, chargeMapper, orderMapper, emrRecordRepository,
                wardRepository, bedRepository, assignmentMapper, billingPort, insuranceSplit,
                idempotencyGuard, objectMapper, sqlSession, clock, transactionManager, null, null);
    }

    public DischargeProcess initiate(String encounterId, String idempotencyKey, InitiateDischargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        InitiateDischargeRequest body = request == null ? new InitiateDischargeRequest(null, null) : request;
        // D-08 按出院类型门禁（发起前校验，非法类型/缺随访/缺告知书/缺原因直接拒绝）。
        DischargeRules.requireDischargeTypeGate(body.dischargeType(), body.reason(),
                body.followUpOwner(), body.followUpPhone(), body.consentDocRef());
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        return idempotencyGuard.execute(actor.userId(), "discharge.initiate:" + encounter.getId(), idempotencyKey, json(body), () -> {
            InpatientEncounterEntity current = encounterRepository.selectById(encounter.getId());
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
        AuthenticatedActor actor = ActorContext.requireStaff();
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
        return idempotencyGuard.execute(actor.userId(), "discharge.complete:" + discharge.getId(), idempotencyKey, json(body), () -> {
            InpatientDischargeEntity current = dischargeMapper.selectById(discharge.getId());
            if (current == null) {
                throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
            }
            InpatientEncounterEntity currentEncounter = encounterRepository.selectById(current.getEncounterId());
            if (currentEncounter == null) {
                throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
            }
            if (DischargeRules.COMPLETED.equals(current.getStatus())
                    || DischargeRules.CANCELLED.equals(current.getStatus())) {
                throw new DomainExceptions.StateConflictException("出院流程已结束");
            }
            // 门禁缺项一次性按实际状态列全：未结算、未缴费、小结未签字分别提示，
            // 不再用「零费用尚未结清 / 实付复核未通过」等笼统文案冒充具体缺项。
            List<String> issues = new ArrayList<>();
            try {
                DischargeRules.requireDischargeTypeGate(current.getDischargeType(), current.getInitiateReason(),
                        current.getFollowUpOwner(), current.getFollowUpPhone(), current.getConsentDocRef());
            } catch (DomainExceptions.ValidationException ex) {
                issues.add(ex.getMessage());
            }
            String summaryIssue = summaryGateIssue(current.getEncounterId());
            if (summaryIssue != null) {
                issues.add(summaryIssue);
            }
            Long openOrders = orderMapper.selectCount(new LambdaQueryWrapper<InpatientOrderEntity>()
                    .eq(InpatientOrderEntity::getEncounterId, current.getEncounterId())
                    .in(InpatientOrderEntity::getStatus, "PENDING_VERIFY", "ACTIVE"));
            if (openOrders != null && openOrders > 0) {
                issues.add("仍有 " + openOrders + " 条未停止的住院医嘱，请先停止医嘱");
            }
            List<InpatientChargeItemEntity> charges = chargeMapper.selectList(
                    new LambdaQueryWrapper<InpatientChargeItemEntity>()
                            .eq(InpatientChargeItemEntity::getEncounterId, current.getEncounterId()));
            long unbilled = charges.stream()
                    .filter(charge -> DischargeRules.UNBILLED.equals(charge.getStatus())).count();
            long refundPending = charges.stream()
                    .filter(charge -> DischargeRules.REFUND_PENDING.equals(charge.getStatus())).count();
            long submitted = charges.stream()
                    .filter(charge -> DischargeRules.SUBMITTED.equals(charge.getStatus())).count();
            if (refundPending > 0) {
                issues.add("仍有 " + refundPending + " 项费用退款处理中，请等待退款确认");
            }
            BigDecimal amount = current.getSettlementAmount() == null
                    ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(current.getSettlementAmount());
            boolean hasSettlementNo = current.getSettlementNo() != null && !current.getSettlementNo().isBlank();
            boolean hasPayOrderNo = current.getPayOrderNo() != null && !current.getPayOrderNo().isBlank();
            PayOrderStatusView payment = null;
            if (unbilled > 0) {
                issues.add("仍有 " + unbilled + " 项费用未结算（尚未提交结算批次），请先提交结算");
            } else if (!hasSettlementNo) {
                issues.add("费用尚未提交结算批次（零费用也需提交确认结清），请先提交结算");
            } else if (amount.signum() < 0) {
                issues.add("结算金额异常，请核实结算批次");
            } else if (amount.signum() > 0 && !hasPayOrderNo) {
                issues.add("费用已提交结算但缴费单尚未生成（无缴费单号），请先核实结算建单后再完成出院");
            } else if (amount.signum() == 0 && !hasPayOrderNo) {
                if (!DischargeRules.SETTLED.equals(current.getSettlementStatus())) {
                    issues.add("零费用结算尚未确认结清，请先提交结算确认");
                } else if (submitted > 0) {
                    issues.add("零费用出院仍有 " + submitted + " 项已提交未结清的费用，请先核实费用状态");
                }
            } else {
                // 已结算且已有缴费单：服务端重新核验实付（PAY-C02），未缴费与金额/归属不符分别提示。
                payment = callBilling(() -> billingPort.queryPayOrder(current.getPayOrderNo()));
                if (payment == null) {
                    issues.add("费用已结算但缴费状态未确认（公共缴费实付复核未通过），请核实缴费后再完成出院");
                } else {
                    String paymentIssue = paymentGateIssue(payment, currentEncounter, current);
                    if (paymentIssue != null) {
                        issues.add(paymentIssue);
                    }
                }
            }
            if (!issues.isEmpty()) {
                throw new DomainExceptions.StateConflictException(
                        "不能完成出院：" + String.join("；", issues));
            }
            PayOrderStatusView checked = payment;
            DischargeProcess result = transactionTemplate.execute(tx -> completeLocked(current.getId(), actor, checked));
            auditRecorder.record("DISCHARGE_COMPLETE", "DISCHARGE", current.getId());
            return result;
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

    private DischargeProcess initiateLocked(long encounterId, AuthenticatedActor actor, InitiateDischargeRequest body) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterRepository.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        InpatientEncounterEntity encounter = lockEncounter(encounterId);
        if (!DischargeRules.IN_HOSPITAL.equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以发起出院");
        }
        InpatientDischargeEntity existing = lockDischarge(encounterId);
        LocalDateTime now = now();
        long actorId = actorId(actor);
        String dischargeType = DischargeRules.dischargeType(body.dischargeType());
        InpatientDischargeEntity row;
        if (existing != null && DischargeRules.CANCELLED.equals(existing.getStatus())) {
            // D-09 取消后可重新发起：uk_discharge_encounter 唯一键下复用取消行重置，
            // 上一次取消留痕保留在 last_cancel_*，重开计数 +1，不再死锁。
            row = existing;
            if (row.getLastCancelReason() == null) {
                row.setLastCancelReason(row.getCancelReason());
            }
            row.setReopenCount((row.getReopenCount() == null ? 0 : row.getReopenCount()) + 1);
            row.setDischargeNo("CY" + IdWorker.getIdStr());
            row.setSettlementNo(null);
            row.setPayOrderNo(null);
            row.setPayerUserId(null);
            row.setSettlementAmount(null);
            row.setSettledAt(null);
            row.setCompletedBy(null);
            row.setCompletedAt(null);
            row.setDischargeSummaryRecordId(null);
            row.setJourneySummaryRecordId(null);
            row.setCancelReason(null);
            row.setDrgHint(null);
        } else if (existing != null) {
            throw new DomainExceptions.StateConflictException("该住院已有出院流程");
        } else {
            row = new InpatientDischargeEntity();
            row.setVersion(0);
            row.setDischargeNo("CY" + IdWorker.getIdStr());
            row.setEncounterId(encounterId);
            row.setReopenCount(0);
            row.setCreatedBy(actorId);
        }
        // D-11 状态机：发起出院即进入出院小结准备 SUMMARY_PENDING
        //（PLANNED → SUMMARY_PENDING → SETTLEMENT_PENDING → COMPLETED）。
        row.setStatus(DischargeRules.SUMMARY_PENDING);
        row.setPlannedDischargeDate(body.plannedDischargeDate());
        row.setInitiatedBy(actorId);
        row.setInitiatedAt(now);
        row.setSettlementStatus(DischargeRules.UNSETTLED);
        row.setDischargeType(dischargeType);
        row.setInitiateReason(trimOrNull(body.reason()));
        row.setFollowUpOwner(trimOrNull(body.followUpOwner()));
        row.setFollowUpPhone(trimOrNull(body.followUpPhone()));
        row.setConsentDocRef(trimOrNull(body.consentDocRef()));
        row.setDebtWarning(0);
        row.setUpdatedBy(actorId);
        if (existing != null) {
            touch(row);
        } else {
            PersistenceFailures.call(() -> {
                dischargeMapper.insert(row);
                return null;
            }, "该住院已有出院流程");
        }
        // D-10 发起出院自动停长期医嘱（未执行计划/任务取消、未提交费用作废，与手动停嘱同口径）。
        stopLongTermOrders(encounterId, actorId, now);
        // D-11 住院记录 IN_HOSPITAL → PENDING_DISCHARGE（完成出院才 DISCHARGED，取消回 IN_HOSPITAL）。
        encounter.setStatus(DischargeRules.PENDING_DISCHARGE);
        encounter.setUpdatedBy(actorId);
        touch(encounter);
        // D-10 生成出院护理任务（宣教/交接清点/带药复诊核对），护士站队列可见可执行。
        createDischargeTasks(encounter, row, actorId, now);
        return toView(dischargeMapper.selectById(row.getId()));
    }

    private void stopLongTermOrders(long encounterId, long actorId, LocalDateTime now) {
        List<InpatientOrderEntity> orders = orderMapper.selectList(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, encounterId)
                .eq(InpatientOrderEntity::getOrderType, "LONG")
                .eq(InpatientOrderEntity::getStatus, "ACTIVE")
                .last("FOR UPDATE"));
        for (InpatientOrderEntity order : orders) {
            order.setStatus("STOPPED");
            order.setStopTime(now);
            order.setStoppedBy(actorId);
            order.setStopReason("发起出院自动停长期医嘱");
            order.setUpdatedBy(actorId);
            if (orderMapper.updateById(order) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("医嘱版本已变化");
            }
            cancelOpenPlans(order.getId(), actorId);
        }
    }

    /** 与 OrderCommandService.cancelOpenPlans 同口径：未开始的计划/任务取消，未提交费用作废。 */
    private void cancelOpenPlans(long orderId, long actorId) {
        if (planMapper == null || taskMapper == null) {
            return;
        }
        List<OrderExecutionPlanEntity> plans = planMapper.selectList(
                new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                        .eq(OrderExecutionPlanEntity::getOrderId, orderId));
        if (plans.isEmpty()) {
            return;
        }
        List<Long> planIds = plans.stream().map(OrderExecutionPlanEntity::getId).toList();
        Map<Long, List<ExecutionTaskEntity>> tasksByPlan = new HashMap<>();
        for (ExecutionTaskEntity task : taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .in(ExecutionTaskEntity::getPlanId, planIds))) {
            tasksByPlan.computeIfAbsent(task.getPlanId(), key -> new ArrayList<>()).add(task);
        }
        List<Long> cancelled = new ArrayList<>();
        for (OrderExecutionPlanEntity plan : plans) {
            if (!Set.of("PENDING", "TASK_CREATED").contains(plan.getStatus())) {
                continue;
            }
            List<ExecutionTaskEntity> tasks = tasksByPlan.getOrDefault(plan.getId(), List.of());
            if (!tasks.isEmpty() && tasks.stream().anyMatch(task ->
                    !Set.of("PENDING", "ASSIGNED", "DELAYED").contains(task.getStatus()))) {
                continue;
            }
            plan.setStatus("CANCELLED");
            plan.setUpdatedBy(actorId);
            if (planMapper.updateById(plan) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("执行计划版本已变化");
            }
            cancelled.add(plan.getId());
            for (ExecutionTaskEntity task : tasks) {
                task.setStatus("CANCELLED");
                task.setUpdatedBy(actorId);
                if (taskMapper.updateById(task) != 1) {
                    throw DomainExceptions.ConcurrencyConflictException.versionConflict("护理任务版本已变化");
                }
            }
        }
        if (cancelled.isEmpty()) {
            return;
        }
        for (InpatientChargeItemEntity charge : chargeMapper.selectList(
                new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getSourceType, "ORDER_ITEM")
                        .in(InpatientChargeItemEntity::getSourceId, cancelled))) {
            if (ChargeVoidPolicy.apply(charge, "发起出院停长期医嘱取消未执行计划，作废该次费用", actorId)
                    != ChargeVoidPolicy.Outcome.UNCHANGED) {
                touch(charge);
            }
        }
    }

    private void createDischargeTasks(
            InpatientEncounterEntity encounter, InpatientDischargeEntity discharge, long actorId, LocalDateTime now) {
        if (taskMapper == null || encounter.getWardId() == null) {
            return;
        }
        Long open = taskMapper.selectCount(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getEncounterId, encounter.getId())
                .isNull(ExecutionTaskEntity::getPlanId)
                .in(ExecutionTaskEntity::getTitle, DISCHARGE_TASK_TITLES)
                .in(ExecutionTaskEntity::getStatus, "PENDING", "ASSIGNED", "IN_PROGRESS", "DELAYED"));
        if (open != null && open > 0) {
            return;
        }
        String[] types = {"EDUCATION", "NURSING_CARE", "NURSING_CARE"};
        String[] descriptions = {
                "出院宣教：用药、饮食活动、复诊时间与异常情况处理告知（出院流程 " + discharge.getDischargeNo() + "）",
                "出院护理交接与物品清点：管路/皮肤评估、物品与病历资料清点交接（出院流程 " + discharge.getDischargeNo() + "）",
                "出院带药与复诊提醒核对：带药清单、随访安排核对（出院流程 " + discharge.getDischargeNo() + "）"};
        for (int i = 0; i < DISCHARGE_TASK_TITLES.size(); i++) {
            ExecutionTaskEntity task = new ExecutionTaskEntity();
            task.setVersion(0);
            task.setEncounterId(encounter.getId());
            task.setWardId(encounter.getWardId());
            task.setTaskType(types[i]);
            task.setTitle(DISCHARGE_TASK_TITLES.get(i));
            task.setDescription(descriptions[i]);
            task.setPlannedAt(now.plusHours(1));
            task.setStatus("PENDING");
            task.setHighRisk(0);
            task.setPoints(BigDecimal.ONE.setScale(2));
            task.setCreatedBy(actorId);
            task.setUpdatedBy(actorId);
            taskMapper.insert(task);
        }
    }

    /** 取消出院时同步取消未执行的出院护理任务，住院状态回 IN_HOSPITAL。 */
    private void rollbackDischargeSideEffects(long encounterId, long actorId) {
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

    private static String trimOrNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private DischargeProcess completeLocked(long dischargeId, AuthenticatedActor actor, PayOrderStatusView payment) {
        sqlSession.clearCache();
        InpatientDischargeEntity located = dischargeMapper.selectById(dischargeId);
        if (located == null) {
            throw new DomainExceptions.ResourceNotFoundException("出院流程不存在");
        }
        InpatientEncounterEntity preview = encounterRepository.selectById(located.getEncounterId());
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
            BedEntity bed = bedRepository.selectById(encounter.getBedId());
            int updated = bedRepository.update(null, new LambdaUpdateWrapper<BedEntity>()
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
        long unbilledLocked = charges.stream()
                .filter(charge -> DischargeRules.UNBILLED.equals(charge.getStatus())).count();
        long refundPendingLocked = charges.stream()
                .filter(charge -> DischargeRules.REFUND_PENDING.equals(charge.getStatus())).count();
        if (unbilledLocked > 0 || refundPendingLocked > 0) {
            List<String> lockedIssues = new ArrayList<>();
            if (unbilledLocked > 0) {
                lockedIssues.add("仍有 " + unbilledLocked + " 项费用未结算（尚未提交结算批次），请先提交结算");
            }
            if (refundPendingLocked > 0) {
                lockedIssues.add("仍有 " + refundPendingLocked + " 项费用退款处理中，请等待退款确认");
            }
            throw new DomainExceptions.StateConflictException(
                    "不能完成出院：" + String.join("；", lockedIssues));
        }
        EmrRecordEntity summary = latestDischargeSummary(encounter.getId());
        if (summary == null) {
            String summaryIssue = summaryGateIssue(encounter.getId());
            throw new DomainExceptions.StateConflictException("不能完成出院：" + summaryIssue);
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
                throw new DomainExceptions.StateConflictException("零费用结算尚未确认结清，请先提交结算确认");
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

    private void markRefundPending(long dischargeId, AuthenticatedActor actor, CancelDischargeRequest body) {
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

    /**
     * 退款补偿恢复（补偿扫描调用）：费用已 REFUND_PENDING 的出院撤销，
     * 以原幂等键重试退款并收尾；已取消视为完成。返回是否已收尾。
     */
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

    private DischargeProcess finalizeRefundLocked(long dischargeId, AuthenticatedActor actor, String reason) {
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

    /**
     * 缴费门禁缺项：未缴费、缴费单归属不符、金额不符分别提示；全部满足返回 null。
     */
    private String paymentGateIssue(PayOrderStatusView payment, InpatientEncounterEntity encounter,
                                    InpatientDischargeEntity discharge) {
        if ("PENDING_PAYMENT".equals(payment.status())) {
            return "费用已结算但未缴费（缴费单待付款），请患者或授权代办完成缴费后再完成出院";
        }
        if (!"PAID".equals(payment.status())) {
            return "费用已结算但未缴费（缴费单" + payStatusLabel(payment.status()) + "），请核实缴费后再完成出院";
        }
        if (!BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT.equals(payment.bizType())
                || !Objects.equals(payment.bizOrderNo(), discharge.getSettlementNo())
                || !Objects.equals(payment.patientId(), text(encounter.getPatientId()))) {
            return "缴费单与本次出院结算不一致，请核实缴费单归属后再完成出院";
        }
        BigDecimal expected = discharge.getSettlementAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(discharge.getSettlementAmount());
        if (payment.amount() == null
                || DischargeRules.money(payment.amount()).compareTo(expected) != 0
                || payment.paidAmount() == null
                || DischargeRules.money(payment.paidAmount()).compareTo(expected) != 0) {
            String paid = payment.paidAmount() == null ? "未确认"
                    : "¥" + DischargeRules.money(payment.paidAmount()).toPlainString();
            return "缴费金额与结算金额不一致（应缴 ¥" + expected.toPlainString()
                    + "，实付 " + paid + "），请核实缴费后再完成出院";
        }
        return null;
    }

    private String payStatusLabel(String status) {
        if (status == null) {
            return "状态未确认";
        }
        return switch (status) {
            case "PENDING_PAYMENT" -> "待付款";
            case "PAID" -> "已付款";
            case "REFUNDED" -> "已退款";
            case "CLOSED" -> "已关闭";
            default -> "状态未确认";
        };
    }

    /**
     * 出院小结门禁缺项：未签字与尚未创建分别提示；已签名/归档返回 null。
     */
    private String summaryGateIssue(long encounterId) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getEncounterId, encounterId)
                .eq(EmrRecordEntity::getRecordType, "DISCHARGE"));
        String unsignedStatus = null;
        for (EmrRecordEntity row : rows) {
            if ("SIGNED".equals(row.getStatus()) || "ARCHIVED".equals(row.getStatus())) {
                return null;
            }
            if (unsignedStatus == null
                    && ("DRAFT".equals(row.getStatus()) || "PENDING_SIGN".equals(row.getStatus()))) {
                unsignedStatus = row.getStatus();
            }
        }
        if (unsignedStatus != null) {
            return "出院小结未签字（当前" + ("PENDING_SIGN".equals(unsignedStatus) ? "待签名" : "草稿")
                    + "），请先完成签字或归档";
        }
        return "尚未创建出院小结，请先创建出院小结并签字";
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
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(EmrRecordOrdering.applyOrder(
                        new QueryWrapper<EmrRecordEntity>()
                                .eq("encounter_id", encounterId)
                                .eq("record_type", "DISCHARGE")
                                .in("status", "SIGNED", "ARCHIVED"))
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private InpatientEncounterEntity requireEncounter(String encounterId) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(parse(encounterId, "住院编号"));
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
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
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
        wardRepository.selectOne(new LambdaQueryWrapper<WardEntity>()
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
        BedEntity bed = bedRepository.selectOne(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getId, bedId)
                .last("FOR UPDATE"));
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        return bed;
    }

    private void assertWard(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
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
        if (encounterRepository.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录版本已变化");
        }
    }

    private void touch(BedEntity row) {
        if (bedRepository.updateById(row) != 1) {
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
