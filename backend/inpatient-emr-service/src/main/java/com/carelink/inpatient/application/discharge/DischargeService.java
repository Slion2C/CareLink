package com.carelink.inpatient.application.discharge;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.discharge.DischargeModels.CancelDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.CompleteDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.DischargeProcess;
import com.carelink.inpatient.application.discharge.DischargeModels.InitiateDischargeRequest;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.BillingPort.PayOrderStatusView;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
@Service
public class DischargeService {
    private static final List<String> DISCHARGE_TASK_TITLES = DischargeRefundRecoveryService.DISCHARGE_TASK_TITLES;
    private final DischargeRefundRecoveryService refundRecoveryService;
    private final InpatientOrderMapper orderMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final BedRepository bedRepository;
    private final OrderExecutionPlanMapper planMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final InpatientDischargeMapper dischargeMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final WardRepository wardRepository;
    private final BedAssignmentMapper assignmentMapper;
    private final BillingPort billingPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final ExecutionTaskMapper taskMapper;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();
    /** 兼容既有单元测试：不配置计划/任务 mapper 时跳过停嘱计划取消与出院任务生成。 */
    public DischargeService( InpatientEncounterRepository encounterRepository, InpatientDischargeMapper dischargeMapper, InpatientChargeItemMapper chargeMapper, InpatientOrderMapper orderMapper, EmrRecordRepository emrRecordRepository, WardRepository wardRepository, BedRepository bedRepository, BedAssignmentMapper assignmentMapper, BillingPort billingPort, InsuranceSplitService insuranceSplit, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper, SqlSession sqlSession, Clock clock, PlatformTransactionManager transactionManager
    ) {
        this(new DischargeRefundRecoveryService( encounterRepository, dischargeMapper, chargeMapper, wardRepository, assignmentMapper, billingPort, insuranceSplit, idempotencyGuard, objectMapper, sqlSession, clock, transactionManager, null), orderMapper, emrRecordRepository, bedRepository, null);
    }
    public DischargeService( InpatientEncounterRepository encounterRepository, InpatientDischargeMapper dischargeMapper, InpatientChargeItemMapper chargeMapper, InpatientOrderMapper orderMapper, EmrRecordRepository emrRecordRepository, WardRepository wardRepository, BedRepository bedRepository, BedAssignmentMapper assignmentMapper, BillingPort billingPort, InsuranceSplitService insuranceSplit, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper, SqlSession sqlSession, Clock clock, PlatformTransactionManager transactionManager, OrderExecutionPlanMapper planMapper, ExecutionTaskMapper taskMapper
    ) {
        this(new DischargeRefundRecoveryService( encounterRepository, dischargeMapper, chargeMapper, wardRepository, assignmentMapper, billingPort, insuranceSplit, idempotencyGuard, objectMapper, sqlSession, clock, transactionManager, taskMapper), orderMapper, emrRecordRepository, bedRepository, planMapper);
    }
    @Autowired
    public DischargeService( DischargeRefundRecoveryService refundRecoveryService, InpatientOrderMapper orderMapper, EmrRecordRepository emrRecordRepository, BedRepository bedRepository, OrderExecutionPlanMapper planMapper
    ) {
        this.refundRecoveryService = refundRecoveryService;
        this.orderMapper = orderMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.bedRepository = bedRepository;
        this.planMapper = planMapper;
        this.encounterRepository = refundRecoveryService.encounterRepository;
        this.dischargeMapper = refundRecoveryService.dischargeMapper;
        this.chargeMapper = refundRecoveryService.chargeMapper;
        this.wardRepository = refundRecoveryService.wardRepository;
        this.assignmentMapper = refundRecoveryService.assignmentMapper;
        this.billingPort = refundRecoveryService.billingPort;
        this.idempotencyGuard = refundRecoveryService.idempotencyGuard;
        this.objectMapper = refundRecoveryService.objectMapper;
        this.sqlSession = refundRecoveryService.sqlSession;
        this.clock = refundRecoveryService.clock;
        this.transactionTemplate = refundRecoveryService.transactionTemplate;
        this.taskMapper = refundRecoveryService.taskMapper;
    }
    @Autowired(required = false)
    public void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        refundRecoveryService.setCompensationEnqueuer(compensationEnqueuer);
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
        refundRecoveryService.setAuditRecorder(auditRecorder);
    }
    public DischargeProcess cancel(String dischargeId, String idempotencyKey, CancelDischargeRequest request) {
        return refundRecoveryService.cancel(dischargeId, idempotencyKey, request);
    }
    public boolean recoverRefund(long dischargeId, long actorId, String reason) {
        return refundRecoveryService.recoverRefund(dischargeId, actorId, reason);
    }
    private static String trimOrNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
    public DischargeProcess initiate(String encounterId, String idempotencyKey, InitiateDischargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        InitiateDischargeRequest body = request == null ? new InitiateDischargeRequest(null, null) : request;
        // D-08 按出院类型门禁（发起前校验，非法类型/缺随访/缺告知书/缺原因直接拒绝）。
        DischargeRules.requireDischargeTypeGate(body.dischargeType(), body.reason(), body.followUpOwner(), body.followUpPhone(), body.consentDocRef());
        InpatientEncounterEntity encounter = refundRecoveryService.requireEncounter(encounterId);
        refundRecoveryService.assertWard(actor, encounter);
        return idempotencyGuard.execute(actor.userId(), "discharge.initiate:" + encounter.getId(), idempotencyKey, refundRecoveryService.json(body), () -> {
            InpatientEncounterEntity current = encounterRepository.selectById(encounter.getId());
            if (current == null) { throw new DomainExceptions.ResourceNotFoundException("住院记录不存在"); }
            if (!DischargeRules.IN_HOSPITAL.equals(current.getStatus())) { throw new DomainExceptions.StateConflictException("只有在院患者可以发起出院"); }
            return transactionTemplate.execute(status -> initiateLocked(encounter.getId(), actor, body));
        });
    }
    public DischargeProcess get(String dischargeId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientDischargeEntity discharge = refundRecoveryService.requireDischarge(dischargeId);
        InpatientEncounterEntity encounter = refundRecoveryService.requireEncounter(DischargeRefundRecoveryService.text(discharge.getEncounterId()));
        refundRecoveryService.assertWardRead(actor, encounter);
        return refundRecoveryService.toView(discharge);
    }
    public DischargeProcess getByEncounter(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireRole( RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
        InpatientEncounterEntity encounter = refundRecoveryService.requireEncounter(encounterId);
        refundRecoveryService.assertWardRead(actor, encounter);
        InpatientDischargeEntity discharge = dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounter.getId()));
        return discharge == null ? null : refundRecoveryService.toView(discharge);
    }
    public DischargeProcess complete(String dischargeId, String idempotencyKey, CompleteDischargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole( RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        CompleteDischargeRequest body = request == null ? new CompleteDischargeRequest(null, null) : request;
        InpatientDischargeEntity discharge = refundRecoveryService.requireDischarge(dischargeId);
        InpatientEncounterEntity encounter = refundRecoveryService.requireEncounter(DischargeRefundRecoveryService.text(discharge.getEncounterId()));
        refundRecoveryService.assertWard(actor, encounter);
        if (body.settlementNo() != null && !body.settlementNo().isBlank()
                && !body.settlementNo().equals(discharge.getSettlementNo())) {
            throw new DomainExceptions.StateConflictException("结算批次与出院流程不一致");
        }
        return idempotencyGuard.execute(actor.userId(), "discharge.complete:" + discharge.getId(), idempotencyKey, refundRecoveryService.json(body), () -> {
            InpatientDischargeEntity current = dischargeMapper.selectById(discharge.getId());
            if (current == null) { throw new DomainExceptions.ResourceNotFoundException("出院流程不存在"); }
            InpatientEncounterEntity currentEncounter = encounterRepository.selectById(current.getEncounterId());
            if (currentEncounter == null) { throw new DomainExceptions.ResourceNotFoundException("住院记录不存在"); }
            if (DischargeRules.COMPLETED.equals(current.getStatus())
                    || DischargeRules.CANCELLED.equals(current.getStatus())) {
                throw new DomainExceptions.StateConflictException("出院流程已结束");
            }
            // 门禁缺项一次性按实际状态列全：未结算、未缴费、小结未签字分别提示，
            // 不再用「零费用尚未结清 / 实付复核未通过」等笼统文案冒充具体缺项。
            List<String> issues = new ArrayList<>();
            try {
                DischargeRules.requireDischargeTypeGate(current.getDischargeType(), current.getInitiateReason(), current.getFollowUpOwner(), current.getFollowUpPhone(), current.getConsentDocRef());
            } catch (DomainExceptions.ValidationException ex) {
                issues.add(ex.getMessage());
            }
            String summaryIssue = summaryGateIssue(current.getEncounterId());
            if (summaryIssue != null) { issues.add(summaryIssue); }
            Long openOrders = orderMapper.selectCount(new LambdaQueryWrapper<InpatientOrderEntity>()
                    .eq(InpatientOrderEntity::getEncounterId, current.getEncounterId())
                    .in(InpatientOrderEntity::getStatus, "PENDING_VERIFY", "ACTIVE"));
            if (openOrders != null && openOrders > 0) { issues.add("仍有 " + openOrders + " 条未停止的住院医嘱，请先停止医嘱"); }
            List<InpatientChargeItemEntity> charges = chargeMapper.selectList( new LambdaQueryWrapper<InpatientChargeItemEntity>()
                            .eq(InpatientChargeItemEntity::getEncounterId, current.getEncounterId()));
            long unbilled = charges.stream()
                    .filter(charge -> DischargeRules.UNBILLED.equals(charge.getStatus())).count();
            long refundPending = charges.stream()
                    .filter(charge -> DischargeRules.REFUND_PENDING.equals(charge.getStatus())).count();
            long submitted = charges.stream()
                    .filter(charge -> DischargeRules.SUBMITTED.equals(charge.getStatus())).count();
            if (refundPending > 0) { issues.add("仍有 " + refundPending + " 项费用退款处理中，请等待退款确认"); }
            BigDecimal amount = current.getSettlementAmount() == null
                    ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(current.getSettlementAmount());
            boolean hasSettlementNo = current.getSettlementNo() != null && !current.getSettlementNo().isBlank();
            boolean hasPayOrderNo = current.getPayOrderNo() != null && !current.getPayOrderNo().isBlank();
            PayOrderStatusView payment = null;
            if (unbilled > 0) { issues.add("仍有 " + unbilled + " 项费用未结算（尚未提交结算批次），请先提交结算"); } else if (!hasSettlementNo) { issues.add("费用尚未提交结算批次（零费用也需提交确认结清），请先提交结算"); } else if (amount.signum() < 0) { issues.add("结算金额异常，请核实结算批次"); } else if (amount.signum() > 0 && !hasPayOrderNo) { issues.add("费用已提交结算但缴费单尚未生成（无缴费单号），请先核实结算建单后再完成出院"); } else if (amount.signum() == 0 && !hasPayOrderNo) {
                if (!DischargeRules.SETTLED.equals(current.getSettlementStatus())) { issues.add("零费用结算尚未确认结清，请先提交结算确认"); } else if (submitted > 0) { issues.add("零费用出院仍有 " + submitted + " 项已提交未结清的费用，请先核实费用状态"); }
            } else {
                // 已结算且已有缴费单：服务端重新核验实付（PAY-C02），未缴费与金额/归属不符分别提示。
                payment = refundRecoveryService.callBilling(() -> billingPort.queryPayOrder(current.getPayOrderNo()));
                if (payment == null) { issues.add("费用已结算但缴费状态未确认（公共缴费实付复核未通过），请核实缴费后再完成出院"); } else {
                    String paymentIssue = paymentGateIssue(payment, currentEncounter, current);
                    if (paymentIssue != null) { issues.add(paymentIssue); }
                }
            }
            if (!issues.isEmpty()) { throw new DomainExceptions.StateConflictException( "不能完成出院：" + String.join("；", issues)); }
            PayOrderStatusView checked = payment;
            DischargeProcess result = transactionTemplate.execute(tx -> completeLocked(current.getId(), actor, checked));
            auditRecorder.record("DISCHARGE_COMPLETE", "DISCHARGE", current.getId());
            return result;
        });
    }
    private DischargeProcess initiateLocked(long encounterId, AuthenticatedActor actor, InitiateDischargeRequest body) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterRepository.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) { refundRecoveryService.lockWard(preview.getWardId()); }
        InpatientEncounterEntity encounter = refundRecoveryService.lockEncounter(encounterId);
        if (!DischargeRules.IN_HOSPITAL.equals(encounter.getStatus())) { throw new DomainExceptions.StateConflictException("只有在院患者可以发起出院"); }
        InpatientDischargeEntity existing = refundRecoveryService.lockDischarge(encounterId);
        LocalDateTime now = refundRecoveryService.now();
        long actorId = refundRecoveryService.actorId(actor);
        String dischargeType = DischargeRules.dischargeType(body.dischargeType());
        InpatientDischargeEntity row;
        if (existing != null && DischargeRules.CANCELLED.equals(existing.getStatus())) {
            // D-09 取消后可重新发起：uk_discharge_encounter 唯一键下复用取消行重置，
            // 上一次取消留痕保留在 last_cancel_*，重开计数 +1，不再死锁。
            row = existing;
            if (row.getLastCancelReason() == null) { row.setLastCancelReason(row.getCancelReason()); }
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
        } else if (existing != null) { throw new DomainExceptions.StateConflictException("该住院已有出院流程"); } else {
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
        if (existing != null) { refundRecoveryService.touch(row); } else {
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
        refundRecoveryService.touch(encounter);
        // D-10 生成出院护理任务（宣教/交接清点/带药复诊核对），护士站队列可见可执行。
        createDischargeTasks(encounter, row, actorId, now);
        return refundRecoveryService.toView(dischargeMapper.selectById(row.getId()));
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
            if (orderMapper.updateById(order) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("医嘱版本已变化"); }
            cancelOpenPlans(order.getId(), actorId);
        }
    }
    private void cancelOpenPlans(long orderId, long actorId) {
        if (planMapper == null || taskMapper == null) { return; }
        List<OrderExecutionPlanEntity> plans = planMapper.selectList( new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                        .eq(OrderExecutionPlanEntity::getOrderId, orderId));
        if (plans.isEmpty()) { return; }
        List<Long> planIds = plans.stream().map(OrderExecutionPlanEntity::getId).toList();
        Map<Long, List<ExecutionTaskEntity>> tasksByPlan = new HashMap<>();
        for (ExecutionTaskEntity task : taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .in(ExecutionTaskEntity::getPlanId, planIds))) {
            tasksByPlan.computeIfAbsent(task.getPlanId(), key -> new ArrayList<>()).add(task);
        }
        List<Long> cancelled = new ArrayList<>();
        for (OrderExecutionPlanEntity plan : plans) {
            if (!Set.of("PENDING", "TASK_CREATED").contains(plan.getStatus())) { continue; }
            List<ExecutionTaskEntity> tasks = tasksByPlan.getOrDefault(plan.getId(), List.of());
            if (!tasks.isEmpty() && tasks.stream().anyMatch(task ->
                    !Set.of("PENDING", "ASSIGNED", "DELAYED").contains(task.getStatus()))) {
                continue;
            }
            plan.setStatus("CANCELLED");
            plan.setUpdatedBy(actorId);
            if (planMapper.updateById(plan) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("执行计划版本已变化"); }
            cancelled.add(plan.getId());
            for (ExecutionTaskEntity task : tasks) {
                task.setStatus("CANCELLED");
                task.setUpdatedBy(actorId);
                if (taskMapper.updateById(task) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("护理任务版本已变化"); }
            }
        }
        if (cancelled.isEmpty()) { return; }
        for (InpatientChargeItemEntity charge : chargeMapper.selectList( new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getSourceType, "ORDER_ITEM")
                        .in(InpatientChargeItemEntity::getSourceId, cancelled))) {
            if (ChargeVoidPolicy.apply(charge, "发起出院停长期医嘱取消未执行计划，作废该次费用", actorId)
                    != ChargeVoidPolicy.Outcome.UNCHANGED) {
                refundRecoveryService.touch(charge);
            }
        }
    }
    private void createDischargeTasks( InpatientEncounterEntity encounter, InpatientDischargeEntity discharge, long actorId, LocalDateTime now) {
        if (taskMapper == null || encounter.getWardId() == null) { return; }
        Long open = taskMapper.selectCount(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getEncounterId, encounter.getId())
                .isNull(ExecutionTaskEntity::getPlanId)
                .in(ExecutionTaskEntity::getTitle, DISCHARGE_TASK_TITLES)
                .in(ExecutionTaskEntity::getStatus, "PENDING", "ASSIGNED", "IN_PROGRESS", "DELAYED"));
        if (open != null && open > 0) { return; }
        String[] types = {"EDUCATION", "NURSING_CARE", "NURSING_CARE"};
        String[] descriptions = {
                "出院宣教：用药、饮食活动、复诊时间与异常情况处理告知（出院流程 " + discharge.getDischargeNo() + "）", "出院护理交接与物品清点：管路/皮肤评估、物品与病历资料清点交接（出院流程 " + discharge.getDischargeNo() + "）", "出院带药与复诊提醒核对：带药清单、随访安排核对（出院流程 " + discharge.getDischargeNo() + "）"};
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
    private DischargeProcess completeLocked(long dischargeId, AuthenticatedActor actor, PayOrderStatusView payment) {
        sqlSession.clearCache();
        InpatientDischargeEntity located = dischargeMapper.selectById(dischargeId);
        if (located == null) { throw new DomainExceptions.ResourceNotFoundException("出院流程不存在"); }
        InpatientEncounterEntity preview = encounterRepository.selectById(located.getEncounterId());
        Long previewBedId = preview == null ? null : preview.getBedId();
        if (preview != null && preview.getWardId() != null) { refundRecoveryService.lockWard(preview.getWardId()); }
        InpatientEncounterEntity encounter = refundRecoveryService.lockEncounter(located.getEncounterId());
        InpatientDischargeEntity discharge = refundRecoveryService.lockDischargeById(dischargeId);
        if (DischargeRules.COMPLETED.equals(discharge.getStatus()) || DischargeRules.CANCELLED.equals(discharge.getStatus())) { throw new DomainExceptions.StateConflictException("出院流程已结束"); }
        LocalDateTime now = refundRecoveryService.now();
        long actorId = refundRecoveryService.actorId(actor);
        List<BedAssignmentEntity> assignments = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounter.getId())
                .in(BedAssignmentEntity::getStatus, "ACTIVE", "RESERVED")
                .last("FOR UPDATE"));
        if ((previewBedId != null || encounter.getBedId() != null)
                && (encounter.getBedId() == null || assignments.isEmpty())) {
            throw new DomainExceptions.StateConflictException("占床状态已变化，不能完成出院");
        }
        for (BedAssignmentEntity assignment : assignments) {
            if (!"ACTIVE".equals(assignment.getStatus()) && !"RESERVED".equals(assignment.getStatus())) { continue; }
            assignment.setStatus("RELEASED");
            assignment.setEndedAt(now);
            assignment.setEndedBy(actorId);
            assignment.setUpdatedBy(actorId);
            refundRecoveryService.touch(assignment);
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
            if (updated != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位版本已变化"); }
        }
        List<InpatientChargeItemEntity> charges = chargeMapper.selectByEncounterForUpdate(encounter.getId());
        long unbilledLocked = charges.stream()
                .filter(charge -> DischargeRules.UNBILLED.equals(charge.getStatus())).count();
        long refundPendingLocked = charges.stream()
                .filter(charge -> DischargeRules.REFUND_PENDING.equals(charge.getStatus())).count();
        if (unbilledLocked > 0 || refundPendingLocked > 0) {
            List<String> lockedIssues = new ArrayList<>();
            if (unbilledLocked > 0) { lockedIssues.add("仍有 " + unbilledLocked + " 项费用未结算（尚未提交结算批次），请先提交结算"); }
            if (refundPendingLocked > 0) { lockedIssues.add("仍有 " + refundPendingLocked + " 项费用退款处理中，请等待退款确认"); }
            throw new DomainExceptions.StateConflictException( "不能完成出院：" + String.join("；", lockedIssues));
        }
        EmrRecordEntity summary = latestDischargeSummary(encounter.getId());
        if (summary == null) {
            String summaryIssue = summaryGateIssue(encounter.getId());
            throw new DomainExceptions.StateConflictException("不能完成出院：" + summaryIssue);
        }
        Long openOrders = orderMapper.selectCount(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, encounter.getId())
                .in(InpatientOrderEntity::getStatus, "PENDING_VERIFY", "ACTIVE"));
        if (openOrders != null && openOrders > 0) { throw new DomainExceptions.StateConflictException("存在未停止的住院医嘱，不能完成出院"); }
        BigDecimal settlementAmount = discharge.getSettlementAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(discharge.getSettlementAmount());
        boolean zero = settlementAmount.signum() == 0
                && (discharge.getPayOrderNo() == null || discharge.getPayOrderNo().isBlank());
        if (zero) {
            if (!DischargeRules.SETTLED.equals(discharge.getSettlementStatus())) { throw new DomainExceptions.StateConflictException("零费用结算尚未确认结清，请先提交结算确认"); }
            for (InpatientChargeItemEntity charge : charges) {
                if (DischargeRules.SUBMITTED.equals(charge.getStatus())) { throw new DomainExceptions.StateConflictException("零费用出院仍有已提交未结清的费用"); }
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
            if (submitted.compareTo(settlementAmount) != 0) { throw new DomainExceptions.StateConflictException("已提交费用合计与结算金额不一致"); }
            if (payment != null && payment.amount() != null && DischargeRules.money(payment.amount()).compareTo(settlementAmount) != 0) { throw new DomainExceptions.StateConflictException("缴费单金额与结算金额不一致"); }
        }
        for (InpatientChargeItemEntity charge : charges) {
            if (discharge.getSettlementNo() != null
                    && discharge.getSettlementNo().equals(charge.getSettlementNo())
                    && DischargeRules.SUBMITTED.equals(charge.getStatus())) {
                charge.setStatus(DischargeRules.SETTLED);
                charge.setSettledAt(now);
                charge.setUpdatedBy(actorId);
                refundRecoveryService.touch(charge);
            }
        }
        encounter.setStatus(DischargeRules.DISCHARGED);
        encounter.setDischargeTime(now);
        encounter.setUpdatedBy(actorId);
        refundRecoveryService.touch(encounter);
        discharge.setStatus(DischargeRules.COMPLETED);
        discharge.setSettlementStatus(DischargeRules.SETTLED);
        discharge.setCompletedBy(actorId);
        discharge.setCompletedAt(now);
        discharge.setSettledAt(now);
        discharge.setDischargeSummaryRecordId(summary.getId());
        discharge.setUpdatedBy(actorId);
        refundRecoveryService.touch(discharge);
        return refundRecoveryService.toView(dischargeMapper.selectById(discharge.getId()));
    }
    private String paymentGateIssue(PayOrderStatusView payment, InpatientEncounterEntity encounter, InpatientDischargeEntity discharge) {
        if ("PENDING_PAYMENT".equals(payment.status())) { return "费用已结算但未缴费（缴费单待付款），请患者或授权代办完成缴费后再完成出院"; }
        if (!"PAID".equals(payment.status())) { return "费用已结算但未缴费（缴费单" + payStatusLabel(payment.status()) + "），请核实缴费后再完成出院"; }
        if (!BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT.equals(payment.bizType())
                || !Objects.equals(payment.bizOrderNo(), discharge.getSettlementNo())
                || !Objects.equals(payment.patientId(), DischargeRefundRecoveryService.text(encounter.getPatientId()))) {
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
        if (status == null) { return "状态未确认"; }
        return switch (status) {
            case "PENDING_PAYMENT" -> "待付款";
            case "PAID" -> "已付款";
            case "REFUNDED" -> "已退款";
            case "CLOSED" -> "已关闭";
            default -> "状态未确认";
        };
    }
    private String summaryGateIssue(long encounterId) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getEncounterId, encounterId)
                .eq(EmrRecordEntity::getRecordType, "DISCHARGE"));
        String unsignedStatus = null;
        for (EmrRecordEntity row : rows) {
            if ("SIGNED".equals(row.getStatus()) || "ARCHIVED".equals(row.getStatus())) { return null; }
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
    private EmrRecordEntity latestDischargeSummary(long encounterId) {
        List<EmrRecordEntity> rows = emrRecordRepository.selectList(EmrRecordOrdering.applyOrder( new QueryWrapper<EmrRecordEntity>()
                                .eq("encounter_id", encounterId)
                                .eq("record_type", "DISCHARGE")
                                .in("status", "SIGNED", "ARCHIVED"))
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }
    private BedEntity lockBed(long bedId) {
        BedEntity bed = bedRepository.selectOne(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getId, bedId)
                .last("FOR UPDATE"));
        if (bed == null) { throw new DomainExceptions.ResourceNotFoundException("床位不存在"); }
        return bed;
    }
}
