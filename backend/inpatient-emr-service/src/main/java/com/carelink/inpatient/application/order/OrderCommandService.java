package com.carelink.inpatient.application.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.ai.OrderDraftTextParser;
import com.carelink.inpatient.application.allergy.AllergyCrossCheck;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.discharge.ChargeCatalog;
import com.carelink.inpatient.application.discharge.ChargeVoidPolicy;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.application.order.OrderFrequencyPlanner.Slot;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderModels.OrderCancelRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderCreateRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderItemInput;
import com.carelink.inpatient.application.order.OrderModels.OrderStopRequest;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderModels.VersionedActionRequest;
import com.carelink.inpatient.application.order.OrderViews.PreparedItem;
import com.carelink.inpatient.application.order.OrderViews.PreparedOrder;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.service.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.AllergyItem;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.AllergyProfile;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Service
public class OrderCommandService {

    private static final Logger log = LoggerFactory.getLogger(OrderCommandService.class);
    private static final String DUPLICATE_ORDER = "医嘱号已存在";
    private static final String DUPLICATE_ITEM = "医嘱明细冲突";
    private static final String DUPLICATE_PLAN = "执行计划已存在";
    private static final String DUPLICATE_TASK = "护理任务已存在";
    private static final String DUPLICATE_CHARGE = "费用项已存在";
    private static final Set<String> IGNORED_ALLERGEN_STATUSES = Set.of(
            "EXCLUDED", "REFUTED", "INACTIVE", "REVOKED");

    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper itemMapper;
    private final OrderExecutionPlanMapper planMapper;
    private final ExecutionTaskMapper taskMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final OrderQueryService queries;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final NotificationPort notificationPort;
    private final InpatientNursePolicy nursePolicy;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final InsuranceSplitService insuranceSplit;
    private final TransactionTemplate transactionTemplate;
    private final String nodeToken;
    private final AtomicInteger sequences = new AtomicInteger();

    public OrderCommandService(
            InpatientOrderMapper orderMapper,
            OrderItemMapper itemMapper,
            OrderExecutionPlanMapper planMapper,
            ExecutionTaskMapper taskMapper,
            InpatientChargeItemMapper chargeMapper,
            InpatientEncounterMapper encounterMapper,
            OrderQueryService queries,
            StaffPort staffPort,
            PatientPort patientPort,
            NotificationPort notificationPort,
            InpatientNursePolicy nursePolicy,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            InsuranceSplitService insuranceSplit,
            PlatformTransactionManager transactionManager
    ) {
        this.orderMapper = orderMapper;
        this.itemMapper = itemMapper;
        this.planMapper = planMapper;
        this.taskMapper = taskMapper;
        this.chargeMapper = chargeMapper;
        this.encounterMapper = encounterMapper;
        this.queries = queries;
        this.staffPort = staffPort;
        this.patientPort = patientPort;
        this.notificationPort = notificationPort;
        this.nursePolicy = nursePolicy;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.insuranceSplit = insuranceSplit;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }

    public Order create(String encounterId, String idempotencyKey, OrderCreateRequest command) {
        AuthenticatedActor actor = requireDoctor();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long encounterKey = OrderRules.parseId(encounterId, "住院记录编号");
        PreparedOrder prepared = prepare(command);
        List<PreparedItem> items = prepareItems(command, prepared);
        return idempotencyGuard.execute(actor.userId(), "D-01:" + encounterKey, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientEncounterEntity encounter = requireOrderable(encounterKey, OrderRules.on(prepared.debtBypassFlag()));
            StaffPort.DoctorBrief doctor = doctorOf(actor, encounter.getAdmittingDepartmentId());
            if (prepared.dryRun()) {
                return OrderViews.preview(OrderRules.text(encounter.getId()), doctor.doctorId(), doctor.doctorName(), prepared, items);
            }
            return write(() -> insertOrder(actor, doctor, encounter, prepared, items));
        });
    }

    public Order submit(String orderId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = requireDoctor();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-04:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.DoctorBrief doctor = doctorOf(actor, encounter.getAdmittingDepartmentId());
            assertAuthorOrSenior(actor, order, doctor);
            assertStatus(order, OrderRules.DRAFT, "只有草稿可以提交校对");
            OrderRules.requireMatch(order.getVersion(), command.version());
            return write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                assertStatus(current, OrderRules.DRAFT, "只有草稿可以提交校对");
                OrderRules.requireMatch(current.getVersion(), command.version());
                current.setStatus(OrderRules.PENDING_VERIFY);
                current.setSubmittedAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                return queries.load(id);
            });
        });
    }

    public Order verify(String orderId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = requireNurseRole();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-07:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.NurseIdentity nurse = nurseOf(actor);
            long nurseId = numericNurseId(nurse);
            nursePolicy.requireEligibleInpatientNurse(nurse.nurseId(), OrderRules.text(encounter.getAdmittingDepartmentId()));
            assertStatus(order, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以校对通过");
            OrderRules.requireMatch(order.getVersion(), command.version());
            if (encounter.getWardId() == null) {
                throw new DomainExceptions.StateConflictException("未分配病区，不能生成护理任务");
            }
            assertVerifyableItems(itemsOf(id));
            assertAllergy(encounter, order, itemsOf(id), command.comment());
            Order saved = write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                InpatientEncounterEntity liveEncounter = requireEncounter(current.getEncounterId());
                List<OrderItemEntity> freshItems = itemsOf(id);
                assertStatus(current, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以校对通过");
                OrderRules.requireMatch(current.getVersion(), command.version());
                if (liveEncounter.getWardId() == null) {
                    throw new DomainExceptions.StateConflictException("未分配病区，不能生成护理任务");
                }
                assertVerifyableItems(freshItems);
                assertAllergy(liveEncounter, current, freshItems, command.comment());
                if (current.getStartTime() == null) {
                    // 存量种子/草稿开始时间为空时以校对时刻起算，避免先报开始时间掩盖过敏拦截结论。
                    current.setStartTime(AdmissionRules.utcNow(clock));
                }
                current.setStatus(OrderRules.ACTIVE);
                current.setVerifiedBy(nurseId);
                current.setVerifiedAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                materialize(current, liveEncounter, freshItems, actor);
                return queries.load(id);
            });
            notifyQuietly(
                    List.of(actor.userId()),
                    NotificationPort.TEMPLATE_NURSING_TASK,
                    Map.of("orderId", saved.orderId(), "status", saved.status()),
                    saved.orderId()
            );
            return saved;
        });
    }

    public Order reject(String orderId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = requireNurseRole();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        String reason = AdmissionRules.reason(command.reason());
        AdmissionRules.optionalVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-08:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.NurseIdentity nurse = nurseOf(actor);
            long nurseId = numericNurseId(nurse);
            nursePolicy.requireEligibleInpatientNurse(nurse.nurseId(), OrderRules.text(encounter.getAdmittingDepartmentId()));
            assertRejectable(order, command);
            Order saved = write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                assertRejectable(current, command);
                current.setStatus(OrderRules.RETURNED);
                current.setRejectedBy(nurseId);
                current.setRejectedAt(AdmissionRules.utcNow(clock));
                current.setRejectReason(reason);
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                return queries.load(id);
            });
            notifyOrderingDoctor(order, encounter, saved);
            return saved;
        });
    }

    public Order stop(String orderId, String idempotencyKey, OrderStopRequest command) {
        AuthenticatedActor actor = requireDoctor();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        String reason = AdmissionRules.reason(command.reason());
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-05:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.DoctorBrief doctor = doctorOf(actor, encounter.getAdmittingDepartmentId());
            assertAuthorOrSenior(actor, order, doctor);
            assertStoppable(order);
            OrderRules.requireMatch(order.getVersion(), command.version());
            LocalDateTime effective = command.effectiveTime() == null
                    ? null
                    : OrderRules.utc(command.effectiveTime());
            return write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                assertStoppable(current);
                OrderRules.requireMatch(current.getVersion(), command.version());
                LocalDateTime stopTime = effective == null ? AdmissionRules.utcNow(clock) : effective;
                current.setStatus(OrderRules.STOPPED);
                current.setStopTime(stopTime);
                current.setStoppedBy(Long.valueOf(doctor.doctorId()));
                current.setStopReason(reason);
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                cancelOpenPlans(id, effective, OrderRules.actorId(actor));
                return queries.load(id);
            });
        });
    }

    public Order cancel(String orderId, String idempotencyKey, OrderCancelRequest command) {
        AuthenticatedActor actor = requireDoctor();
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        String reason = AdmissionRules.reason(command.reason());
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-06:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.DoctorBrief doctor = doctorOf(actor, encounter.getAdmittingDepartmentId());
            assertAuthorOrSenior(actor, order, doctor);
            assertCancellable(order);
            OrderRules.requireMatch(order.getVersion(), command.version());
            return write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                assertCancellable(current);
                OrderRules.requireMatch(current.getVersion(), command.version());
                current.setStatus(OrderRules.CANCELLED);
                current.setCancelReason(reason);
                current.setCancelledAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                cancelItems(id, reason, OrderRules.actorId(actor));
                return queries.load(id);
            });
        });
    }

    private Order insertOrder(
            AuthenticatedActor actor,
            StaffPort.DoctorBrief doctor,
            InpatientEncounterEntity encounter,
            PreparedOrder prepared,
            List<PreparedItem> items
    ) {
        Long actorId = OrderRules.actorId(actor);
        InpatientOrderEntity order = new InpatientOrderEntity();
        order.setVersion(0);
        order.setEncounterId(encounter.getId());
        order.setDoctorId(Long.valueOf(doctor.doctorId()));
        order.setOrderType(prepared.orderType());
        order.setStatus(OrderRules.DRAFT);
        order.setSource(prepared.source());
        order.setRelatedIntentId(prepared.relatedIntentId());
        order.setStartTime(OrderRules.utc(prepared.startTime()));
        order.setDebtBypassFlag(prepared.debtBypassFlag());
        order.setIsVerbal(prepared.isVerbal());
        order.setCreatedBy(actorId);
        order.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(
                () -> {
                    order.setId(null);
                    order.setOrderNo(OrderRules.orderNo(clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> orderMapper.insert(order),
                order::getOrderNo,
                DUPLICATE_ORDER,
                DUPLICATE_ORDER
        );
        for (PreparedItem item : items) {
            OrderItemEntity row = new OrderItemEntity();
            row.setVersion(0);
            row.setOrderId(order.getId());
            row.setItemType(item.itemType());
            row.setItemCode(item.itemCode());
            row.setItemName(item.itemName());
            row.setExternalItemId(item.externalItemId());
            row.setSpecification(item.specification());
            row.setQuantity(item.quantity());
            row.setUnit(item.unit());
            row.setUnitPrice(item.unitPrice());
            row.setAmount(item.amount());
            row.setDosage(item.dosage());
            row.setDosageUnit(item.dosageUnit());
            row.setFrequencyCode(item.frequencyCode());
            row.setRouteCode(item.routeCode());
            row.setDurationDays(item.durationDays());
            row.setDetailJson(item.detailJson());
            row.setStatus(OrderRules.ACTIVE);
            row.setHighRisk(item.highRisk());
            row.setSkinTestRequired(item.skinTestRequired());
            row.setSkinTestResult(item.skinTestResult());
            row.setCreatedBy(actorId);
            row.setUpdatedBy(actorId);
            insertRow(() -> itemMapper.insert(row), DUPLICATE_ITEM);
        }
        return queries.load(order.getId());
    }

    private void materialize(
            InpatientOrderEntity order,
            InpatientEncounterEntity encounter,
            List<OrderItemEntity> items,
            AuthenticatedActor actor
    ) {
        Long actorId = OrderRules.actorId(actor);
        for (OrderItemEntity item : items) {
            List<Slot> slots = OrderFrequencyPlanner.split(
                    order.getOrderType(),
                    OrderRules.offset(order.getStartTime()),
                    item.getFrequencyCode(),
                    item.getDurationDays()
            );
            for (Slot slot : slots) {
                OrderExecutionPlanEntity plan = findPlan(item.getId(), slot);
                if (plan == null) {
                    plan = insertPlan(order, item, slot, actorId);
                }
                ensureTask(plan, encounter, item, actorId);
                ensureCharge(plan, encounter, item, actorId);
            }
        }
    }

    private OrderExecutionPlanEntity insertPlan(
            InpatientOrderEntity order,
            OrderItemEntity item,
            Slot slot,
            Long actorId
    ) {
        OrderExecutionPlanEntity plan = new OrderExecutionPlanEntity();
        plan.setVersion(0);
        plan.setOrderId(order.getId());
        plan.setOrderItemId(item.getId());
        plan.setPlanDate(slot.planDate());
        plan.setPlannedTime(slot.plannedTimeUtc());
        plan.setSequenceNo(slot.sequenceNo());
        plan.setCycleCode(slot.cycleCode());
        plan.setPlannedQuantity(item.getQuantity());
        plan.setStatus(OrderRules.TASK_CREATED);
        plan.setCreatedBy(actorId);
        plan.setUpdatedBy(actorId);
        insertRow(() -> planMapper.insert(plan), DUPLICATE_PLAN);
        return plan;
    }

    private OrderExecutionPlanEntity findPlan(Long itemId, Slot slot) {
        return planMapper.selectOne(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getOrderItemId, itemId)
                .eq(OrderExecutionPlanEntity::getPlanDate, slot.planDate())
                .eq(OrderExecutionPlanEntity::getSequenceNo, slot.sequenceNo()));
    }

    private void ensureTask(
            OrderExecutionPlanEntity plan,
            InpatientEncounterEntity encounter,
            OrderItemEntity item,
            Long actorId
    ) {
        Long existing = taskMapper.selectCount(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getPlanId, plan.getId()));
        if (existing != null && existing > 0) {
            return;
        }
        ExecutionTaskEntity task = new ExecutionTaskEntity();
        task.setVersion(0);
        task.setPlanId(plan.getId());
        task.setEncounterId(encounter.getId());
        task.setWardId(encounter.getWardId());
        task.setTaskType(OrderRules.taskType(item.getItemType(), item.getRouteCode()));
        task.setTitle(item.getItemName());
        task.setDescription(taskDescription(item));
        task.setShiftCode(OrderRules.shiftCode(plan.getPlannedTime()));
        task.setPlannedAt(plan.getPlannedTime());
        task.setStatus(OrderRules.PENDING);
        task.setHighRisk(item.getHighRisk() == null ? 0 : item.getHighRisk());
        task.setPoints(OrderRules.on(item.getHighRisk()) ? new BigDecimal("2.00") : new BigDecimal("1.00"));
        task.setCreatedBy(actorId);
        task.setUpdatedBy(actorId);
        insertRow(() -> taskMapper.insert(task), DUPLICATE_TASK);
    }

    private void ensureCharge(
            OrderExecutionPlanEntity plan,
            InpatientEncounterEntity encounter,
            OrderItemEntity item,
            Long actorId
    ) {
        String chargeKey = "ORD-PLAN-" + plan.getId();
        Long existing = chargeMapper.selectCount(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getChargeKey, chargeKey));
        if (existing != null && existing > 0) {
            return;
        }
        BigDecimal quantity = plan.getPlannedQuantity() == null ? item.getQuantity() : plan.getPlannedQuantity();
        BigDecimal unitPrice = OrderRules.money(item.getUnitPrice());
        InpatientChargeItemEntity charge = new InpatientChargeItemEntity();
        charge.setVersion(0);
        charge.setChargeKey(chargeKey);
        charge.setEncounterId(encounter.getId());
        charge.setSourceType(OrderRules.ORDER_ITEM);
        charge.setSourceId(plan.getId());
        charge.setItemCode(item.getItemCode());
        charge.setItemName(item.getItemName());
        charge.setQuantity(quantity);
        charge.setUnit(item.getUnit());
        charge.setUnitPrice(unitPrice);
        charge.setAmount(OrderRules.amount(quantity, unitPrice));
        charge.setChargeDate(plan.getPlanDate());
        charge.setStatus(OrderRules.UNBILLED);
        // 目录分类按医嘱 itemType，单价取医嘱明细 unitPrice 快照（前端不传价）；
        // 同步医保拆分与 flags，医保待确认时拆分金额留空。
        insuranceSplit.apply(charge, encounter.getInsuranceType(),
                ChargeCatalog.classify(OrderRules.ORDER_ITEM, item.getItemCode(), item.getItemType()));
        charge.setCreatedBy(actorId);
        charge.setUpdatedBy(actorId);
        insertRow(() -> chargeMapper.insert(charge), DUPLICATE_CHARGE);
    }

    private void cancelOpenPlans(long orderId, LocalDateTime effectiveUtc, Long actorId) {
        List<OrderExecutionPlanEntity> plans = plansOf(orderId);
        if (plans.isEmpty()) {
            return;
        }
        List<Long> planIds = new ArrayList<>();
        for (OrderExecutionPlanEntity plan : plans) {
            planIds.add(plan.getId());
        }
        Map<Long, List<ExecutionTaskEntity>> tasksByPlan = new HashMap<>();
        for (ExecutionTaskEntity task : taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .in(ExecutionTaskEntity::getPlanId, planIds))) {
            tasksByPlan.computeIfAbsent(task.getPlanId(), key -> new ArrayList<>()).add(task);
        }
        List<Long> cancelled = new ArrayList<>();
        for (OrderExecutionPlanEntity plan : plans) {
            if (!OrderRules.OPEN_PLAN_STATUSES.contains(plan.getStatus())) {
                continue;
            }
            if (effectiveUtc != null && plan.getPlannedTime() != null && plan.getPlannedTime().isBefore(effectiveUtc)) {
                continue;
            }
            List<ExecutionTaskEntity> tasks = tasksByPlan.getOrDefault(plan.getId(), List.of());
            if (!tasks.isEmpty() && tasks.stream().anyMatch(task -> !unstarted(task))) {
                continue;
            }
            plan.setStatus(OrderRules.CANCELLED);
            plan.setUpdatedBy(actorId);
            touchPlan(plan);
            cancelled.add(plan.getId());
            for (ExecutionTaskEntity task : tasks) {
                task.setStatus(OrderRules.CANCELLED);
                task.setUpdatedBy(actorId);
                touchTask(task);
            }
        }
        if (cancelled.isEmpty()) {
            return;
        }
        // Phase 5：停嘱取消未执行计划并退费——UNBILLED 作废，已提交/已结算不自动退、仅记录。
        for (InpatientChargeItemEntity charge : chargeMapper.selectList(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getSourceType, OrderRules.ORDER_ITEM)
                .in(InpatientChargeItemEntity::getSourceId, cancelled))) {
            if (ChargeVoidPolicy.apply(charge, "停嘱取消未执行计划，作废该次费用", actorId)
                    != ChargeVoidPolicy.Outcome.UNCHANGED) {
                touchCharge(charge);
            }
        }
    }

    private static boolean unstarted(ExecutionTaskEntity task) {
        return task != null && OrderRules.CANCELLABLE_TASK_STATUSES.contains(task.getStatus());
    }

    private void cancelItems(long orderId, String reason, Long actorId) {
        for (OrderItemEntity item : itemsOf(orderId)) {
            if (OrderRules.CANCELLED.equals(item.getStatus())) {
                continue;
            }
            item.setStatus(OrderRules.CANCELLED);
            item.setCancelReason(reason);
            item.setUpdatedBy(actorId);
            touchItem(item);
        }
    }

    /**
     * 零价重复明细不可校对计费：同一医嘱内规范化同名明细重复且含零价时拦截，
     * 避免批量草稿重复拆分（如「复查尿常规」+「尿常规」¥0）校对后重复生成任务/费用。
     * 单条零价（目录未匹配、医生已知悉）不在此拦截，仍由前端草稿提示未匹配价格。
     */
    private static void assertVerifyableItems(List<OrderItemEntity> items) {
        java.util.Map<String, List<OrderItemEntity>> byName = new HashMap<>();
        for (OrderItemEntity item : items) {
            if (item.getItemName() == null || OrderRules.CANCELLED.equals(item.getStatus())) {
                continue;
            }
            String key = OrderDraftTextParser.normalizeItemName(item.getItemName());
            if (!key.isEmpty()) {
                byName.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
            }
        }
        for (List<OrderItemEntity> group : byName.values()) {
            if (group.size() > 1 && group.stream().anyMatch(item ->
                    item.getUnitPrice() == null || item.getUnitPrice().signum() <= 0)) {
                throw new DomainExceptions.StateConflictException(
                        "医嘱含零价重复明细（" + group.get(0).getItemName()
                                + "），请驳回后删除重复草稿再校对，避免重复计费");
            }
        }
    }

    private void assertAllergy(
            InpatientEncounterEntity encounter,
            InpatientOrderEntity order,
            List<OrderItemEntity> items,
            String confirmationReason
    ) {
        boolean drug = false;
        for (OrderItemEntity item : items) {
            if ("DRUG".equals(item.getItemType())) {
                drug = true;
                break;
            }
        }
        if (!drug) {
            return;
        }
        AllergyProfile profile = patientPort.getAllergies(
                OrderRules.text(encounter.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                        null,
                        OrderRules.text(encounter.getId()),
                        null
                )
        );
        if (profile == null) {
            throw new DomainExceptions.ExternalServiceException("过敏查询返回空响应");
        }
        if ("UNKNOWN".equals(profile.allergyStatus()) && !OrderRules.on(order.getDebtBypassFlag())) {
            throw new DomainExceptions.StateConflictException("过敏史未核实，禁止发药");
        }
        if (!"HAS_ALLERGY".equals(profile.allergyStatus())) {
            return;
        }
        // 与 AI 预审共用过敏交叉规则（β-内酰胺交叉）：预审 HOLD 的医嘱校对同样拦截。
        // 重度+交叉硬拦截不可校对通过；中/轻/未分级警告，须传确认理由（comment）才放行。
        String warning = null;
        for (OrderItemEntity item : items) {
            if (!"DRUG".equals(item.getItemType()) || item.getItemName() == null) {
                continue;
            }
            for (AllergyItem allergen : profile.items()) {
                if (!blockingAllergen(allergen)) {
                    continue;
                }
                AllergyCrossCheck.Kind kind = AllergyCrossCheck.check(
                        item.getItemName(), allergen.allergenName());
                if (kind == AllergyCrossCheck.Kind.NONE
                        && item.getItemCode() != null) {
                    kind = AllergyCrossCheck.check(item.getItemCode(), allergen.allergenName());
                }
                if (kind == AllergyCrossCheck.Kind.NONE) {
                    continue;
                }
                String detail = "患者" + AllergyCrossCheck.severityLabel(allergen.severity())
                        + "过敏原「" + allergen.allergenName() + "」与医嘱药品「" + item.getItemName() + "」"
                        + (kind == AllergyCrossCheck.Kind.BETA_LACTAM_CROSS
                                ? "存在β-内酰胺类交叉过敏风险" : "直接冲突");
                if (AllergyCrossCheck.isSevere(allergen.severity())) {
                    throw new DomainExceptions.StateConflictException(
                            "过敏硬拦截：" + detail + "，禁止校对通过，请驳回并更换药品");
                }
                if (warning == null) {
                    warning = detail;
                }
            }
        }
        if (warning != null && (confirmationReason == null || confirmationReason.isBlank())) {
            throw new DomainExceptions.StateConflictException(
                    "过敏交叉警告：" + warning + "。如确认校对，请填写确认理由后重试");
        }
    }

    private PreparedOrder prepare(OrderCreateRequest command) {
        return new PreparedOrder(
                OrderRules.oneOf(command.orderType(), OrderRules.ORDER_TYPES, "医嘱类型"),
                OrderRules.oneOf(command.source(), OrderRules.SOURCES, "医嘱来源"),
                OrderRules.optionalId(command.relatedIntentId(), "来源意图编号"),
                command.startTime(),
                OrderRules.flag(command.debtBypassFlag()),
                OrderRules.flag(command.isVerbal()),
                Boolean.TRUE.equals(command.dryRun())
        );
    }

    private List<PreparedItem> prepareItems(OrderCreateRequest command, PreparedOrder prepared) {
        if (command.items() == null || command.items().isEmpty()) {
            throw new DomainExceptions.ValidationException("医嘱明细不能为空");
        }
        List<PreparedItem> items = new ArrayList<>();
        for (OrderItemInput input : command.items()) {
            if (input == null) {
                throw new DomainExceptions.ValidationException("医嘱明细不能为空");
            }
            String detailJson = detailJson(input);
            List<Slot> slots = OrderFrequencyPlanner.split(
                    prepared.orderType(),
                    prepared.startTime(),
                    input.frequencyCode(),
                    input.durationDays()
            );
            items.add(PreparedItem.from(input, detailJson, ConfigJson.read(objectMapper, detailJson), slots, prepared.orderType()));
        }
        return List.copyOf(items);
    }

    private String detailJson(OrderItemInput item) {
        boolean hasDetail = item.detail() != null && !item.detail().isNull();
        if (!hasDetail && item.sortNo() == null) {
            return null;
        }
        ObjectNode node = objectMapper.createObjectNode();
        if (hasDetail && item.detail().isObject()) {
            item.detail().fields().forEachRemaining(entry -> node.set(entry.getKey(), entry.getValue()));
        } else if (hasDetail) {
            node.set("detail", item.detail());
        }
        if (item.sortNo() != null) {
            node.put("sortNo", item.sortNo());
        }
        return ConfigJson.write(objectMapper, node);
    }

    private void assertAuthorOrSenior(AuthenticatedActor actor, InpatientOrderEntity order, StaffPort.DoctorBrief doctor) {
        if (Objects.equals(order.getDoctorId(), Long.valueOf(doctor.doctorId()))) {
            return;
        }
        if (actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF)) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("只有开立医生本人或同科室主治、主任可以操作该医嘱");
    }

    private static void assertStatus(InpatientOrderEntity order, String expected, String message) {
        if (!expected.equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException(message);
        }
    }

    private static void assertStoppable(InpatientOrderEntity order) {
        if (!OrderRules.LONG.equals(order.getOrderType()) || !OrderRules.ACTIVE.equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有执行中的长期医嘱可以停止");
        }
    }

    private static void assertCancellable(InpatientOrderEntity order) {
        if (!OrderRules.CANCELLABLE.contains(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前状态不能取消医嘱");
        }
    }

    private static void assertRejectable(InpatientOrderEntity order, ReasonRequest command) {
        if (command.expectedStatus() != null && !command.expectedStatus().isBlank()
                && !command.expectedStatus().equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("医嘱状态已变化");
        }
        assertStatus(order, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以驳回");
        OrderRules.optionalMatch(order.getVersion(), command.version());
    }

    private StaffPort.DoctorBrief doctorOf(AuthenticatedActor actor, Long departmentId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        try {
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    private StaffPort.NurseIdentity nurseOf(AuthenticatedActor actor) {
        try {
            return staffPort.getNurseByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
    }

    private InpatientEncounterEntity requireOrderable(long id, boolean debtBypass) {
        InpatientEncounterEntity encounter = requireEncounter(id);
        if (OrderRules.IN_HOSPITAL.equals(encounter.getStatus())) {
            return encounter;
        }
        if (debtBypass && OrderRules.PRE_ADMISSION.equals(encounter.getStatus())) {
            return encounter;
        }
        throw new DomainExceptions.StateConflictException("当前住院状态不能开立医嘱");
    }

    private InpatientEncounterEntity requireEncounter(Long id) {
        if (id == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientOrderEntity requireOrder(long id) {
        InpatientOrderEntity order = orderMapper.selectById(id);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("医嘱不存在");
        }
        return order;
    }

    private List<OrderItemEntity> itemsOf(long orderId) {
        return itemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                .eq(OrderItemEntity::getOrderId, orderId)
                .orderByAsc(OrderItemEntity::getId));
    }

    private List<OrderExecutionPlanEntity> plansOf(long orderId) {
        return planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getOrderId, orderId)
                .orderByAsc(OrderExecutionPlanEntity::getPlanDate)
                .orderByAsc(OrderExecutionPlanEntity::getSequenceNo)
                .orderByAsc(OrderExecutionPlanEntity::getId));
    }

    private void notifyOrderingDoctor(InpatientOrderEntity order, InpatientEncounterEntity encounter, Order saved) {
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(
                    OrderRules.text(order.getDoctorId()),
                    OrderRules.text(encounter.getAdmittingDepartmentId())
            );
            if (doctor.userId() == null || doctor.userId().isBlank()) {
                log.warn("开立医生没有登录账号，驳回通知已跳过: orderId={}", saved.orderId());
                return;
            }
            notifyQuietly(
                    List.of(doctor.userId()),
                    NotificationPort.TEMPLATE_NURSING_TASK,
                    Map.of("orderId", saved.orderId(), "status", saved.status(), "action", "ORDER_RETURNED"),
                    saved.orderId()
            );
        } catch (RuntimeException ex) {
            log.warn("驳回通知失败，医嘱状态已保存: orderId={}, {}", saved.orderId(), ex.getMessage());
        }
    }

    private void notifyQuietly(List<String> userIds, String template, Map<String, String> params, String orderId) {
        try {
            if (userIds == null || userIds.isEmpty() || orderId == null) {
                log.warn("医嘱通知缺少收件人或医嘱编号: orderId={}", orderId);
                return;
            }
            notificationPort.sendBatch(userIds, template, params, "ORDER", orderId);
        } catch (RuntimeException ex) {
            log.warn("医嘱通知失败，医嘱状态已保存: orderId={}, {}", orderId, ex.getMessage());
        }
    }

    private static String taskDescription(OrderItemEntity item) {
        String dosage = item.getDosage() == null ? "" : item.getDosage().trim();
        String route = item.getRouteCode() == null ? "" : item.getRouteCode().trim();
        String text = (dosage + " " + route).trim();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= 1000 ? text : text.substring(0, 1000);
    }

    /**
     * 临床保守拦截：除 EXCLUDED/REFUTED/INACTIVE/REVOKED 外，PENDING 待核项同样阻止药品校对
     * （已由 OrderReviewFixesTest 固化）；AI 预审与 SBAR 展示须显式标注“待核”以区分已确认事实。
     */
    private static boolean blockingAllergen(AllergyItem item) {
        if (item == null || item.allergenName() == null || item.allergenName().isBlank()) {
            return false;
        }
        if (item.status() == null || item.status().isBlank()) {
            return true;
        }
        return !IGNORED_ALLERGEN_STATUSES.contains(item.status().trim().toUpperCase(Locale.ROOT));
    }

    private static long numericNurseId(StaffPort.NurseIdentity nurse) {
        if (nurse == null || nurse.nurseId() == null || nurse.nurseId().isBlank()) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
        try {
            return Long.parseLong(nurse.nurseId().trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士档案编号无效");
        }
    }

    private void touchOrder(InpatientOrderEntity order) {
        PersistenceFailures.update(() -> orderMapper.updateById(order), DUPLICATE_ORDER);
    }

    private void touchItem(OrderItemEntity item) {
        PersistenceFailures.update(() -> itemMapper.updateById(item), DUPLICATE_ITEM);
    }

    private void touchPlan(OrderExecutionPlanEntity plan) {
        PersistenceFailures.update(() -> planMapper.updateById(plan), DUPLICATE_PLAN);
    }

    private void touchTask(ExecutionTaskEntity task) {
        PersistenceFailures.update(() -> taskMapper.updateById(task), DUPLICATE_TASK);
    }

    private void touchCharge(InpatientChargeItemEntity charge) {
        PersistenceFailures.update(() -> chargeMapper.updateById(charge), DUPLICATE_CHARGE);
    }

    private static void insertRow(java.util.function.IntSupplier action, String duplicateMessage) {
        int rows = PersistenceFailures.insert(action, duplicateMessage);
        if (rows != 1) {
            throw new IllegalStateException("插入没有写入一行");
        }
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private void flush() {
        sqlSession.clearCache();
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> {
            sqlSession.clearCache();
            return action.get();
        });
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private static AuthenticatedActor requireDoctor() {
        return ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
    }

    private static AuthenticatedActor requireNurseRole() {
        return ActorContext.requireRole(RoleCode.NURSE, RoleCode.HEAD_NURSE);
    }
}
