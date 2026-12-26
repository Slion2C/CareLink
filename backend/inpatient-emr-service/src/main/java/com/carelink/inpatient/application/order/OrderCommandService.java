package com.carelink.inpatient.application.order;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderModels.OrderCancelRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderCreateRequest;
import com.carelink.inpatient.application.order.OrderModels.OrderStopRequest;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderModels.SkinTestResultRequest;
import com.carelink.inpatient.application.order.OrderModels.VersionedActionRequest;
import com.carelink.inpatient.application.order.OrderViews.PreparedItem;
import com.carelink.inpatient.application.order.OrderViews.PreparedOrder;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.service.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
@Service
public class OrderCommandService {
    private static final Logger log = LoggerFactory.getLogger(OrderCommandService.class);
    private static final String DUPLICATE_ORDER = "医嘱号已存在";
    private static final String DUPLICATE_ITEM = "医嘱明细冲突";
    private final OrderValidationGuard validationGuard;
    private final OrderExecutionMaterializer materializer;
    private final OrderQueryService queries;
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper itemMapper;
    private final OrderExecutionPlanMapper planMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final NotificationPort notificationPort;
    private final InpatientNursePolicy nursePolicy;
    private final IdempotencyGuard idempotencyGuard;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final StaffPort staffPort;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final String nodeToken;
    private final AtomicInteger sequences = new AtomicInteger();
    public OrderCommandService(
            InpatientOrderMapper orderMapper, OrderItemMapper itemMapper, OrderExecutionPlanMapper planMapper,
            ExecutionTaskMapper taskMapper, InpatientChargeItemMapper chargeMapper, InpatientEncounterMapper encounterMapper,
            OrderQueryService queries, StaffPort staffPort, PatientPort patientPort, NotificationPort notificationPort,
            InpatientNursePolicy nursePolicy, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper,
            SqlSession sqlSession, Clock clock, InsuranceSplitService insuranceSplit,
            PlatformTransactionManager transactionManager, WardMapper wardMapper, DoctorAssignmentMapper doctorAssignmentMapper
    ) {
        this(new OrderValidationGuard(patientPort, chargeMapper, objectMapper, wardMapper, doctorAssignmentMapper, staffPort),
                new OrderExecutionMaterializer(itemMapper, planMapper, taskMapper, chargeMapper, insuranceSplit, sqlSession),
                queries, orderMapper, itemMapper, planMapper, encounterMapper, notificationPort,
                nursePolicy, idempotencyGuard, clock, transactionManager);
    }
    @Autowired
    public OrderCommandService(
            OrderValidationGuard validationGuard, OrderExecutionMaterializer materializer, OrderQueryService queries,
            InpatientOrderMapper orderMapper, OrderItemMapper itemMapper, OrderExecutionPlanMapper planMapper,
            InpatientEncounterMapper encounterMapper, NotificationPort notificationPort, InpatientNursePolicy nursePolicy,
            IdempotencyGuard idempotencyGuard, Clock clock, PlatformTransactionManager transactionManager
    ) {
        this.validationGuard = validationGuard;
        this.materializer = materializer;
        this.queries = queries;
        this.orderMapper = orderMapper;
        this.itemMapper = itemMapper;
        this.planMapper = planMapper;
        this.encounterMapper = encounterMapper;
        this.notificationPort = notificationPort;
        this.nursePolicy = nursePolicy;
        this.idempotencyGuard = idempotencyGuard;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.staffPort = validationGuard.staffPort;
        this.objectMapper = validationGuard.objectMapper;
        this.sqlSession = materializer.sqlSession;
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }
    public Order create(String encounterId, String idempotencyKey, OrderCreateRequest command) {
        AuthenticatedActor actor = OrderValidationGuard.requireDoctor();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long encounterKey = OrderRules.parseId(encounterId, "住院记录编号");
        PreparedOrder prepared = validationGuard.prepare(command);
        List<PreparedItem> items = validationGuard.prepareItems(command, prepared);
        return idempotencyGuard.execute(actor.userId(), "D-01:" + encounterKey, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientEncounterEntity encounter = requireEncounter(encounterKey);
            PreparedOrder gated = validationGuard.evaluateGates(actor, encounter, prepared, command);
            StaffPort.DoctorBrief doctor = validationGuard.doctorOf(actor, encounter.getAdmittingDepartmentId());
            validationGuard.assertDoctorOrderScope(actor, encounter, doctor);
            if (gated.dryRun()) {
                return OrderViews.preview(OrderRules.text(encounter.getId()), doctor.doctorId(), doctor.doctorName(), gated, items);
            }
            return write(() -> {
                // 事务内复检门禁事实（欠费/住院状态可能已变化），以复检结论落库。
                InpatientEncounterEntity fresh = requireEncounter(encounterKey);
                PreparedOrder rechecked = validationGuard.evaluateGates(actor, fresh, prepared, command);
                return insertOrder(actor, doctor, fresh, rechecked, items);
            });
        });
    }
    public Order submit(String orderId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = OrderValidationGuard.requireDoctor();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-04:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.DoctorBrief doctor = validationGuard.doctorOf(actor, encounter.getAdmittingDepartmentId());
            validationGuard.assertAuthorOrSenior(actor, order, doctor);
            OrderValidationGuard.assertStatus(order, OrderRules.DRAFT, "只有草稿可以提交校对");
            OrderRules.requireMatch(order.getVersion(), command.version());
            // D-15：提交时过敏预检（不等到护士校对才发现），核对时再复检。
            validationGuard.assertAllergy(encounter, order, itemsOf(id), command.comment());
            return write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                InpatientEncounterEntity liveEncounter = requireEncounter(current.getEncounterId());
                OrderValidationGuard.assertStatus(current, OrderRules.DRAFT, "只有草稿可以提交校对");
                OrderRules.requireMatch(current.getVersion(), command.version());
                validationGuard.assertAllergy(liveEncounter, current, itemsOf(id), command.comment());
                current.setStatus(OrderRules.PENDING_VERIFY);
                current.setSubmittedAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                return queries.load(id);
            });
        });
    }
    public Order verify(String orderId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = OrderValidationGuard.requireNurseRole();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-07:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.NurseIdentity nurse = validationGuard.nurseOf(actor);
            long nurseId = OrderValidationGuard.numericNurseId(nurse);
            nursePolicy.requireEligibleInpatientNurse(nurse.nurseId(), OrderRules.text(encounter.getAdmittingDepartmentId()));
            validationGuard.assertNurseWardScope(actor, encounter);
            OrderValidationGuard.assertStatus(order, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以校对通过");
            OrderRules.requireMatch(order.getVersion(), command.version());
            if (encounter.getWardId() == null) {
                throw new DomainExceptions.StateConflictException("未分配病区，不能生成护理任务");
            }
            OrderValidationGuard.assertVerifyableItems(itemsOf(id));
            validationGuard.assertAllergy(encounter, order, itemsOf(id), command.comment());
            OrderValidationGuard.assertSkinTest(itemsOf(id));
            Order saved = write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                InpatientEncounterEntity liveEncounter = requireEncounter(current.getEncounterId());
                List<OrderItemEntity> freshItems = itemsOf(id);
                OrderValidationGuard.assertStatus(current, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以校对通过");
                OrderRules.requireMatch(current.getVersion(), command.version());
                if (liveEncounter.getWardId() == null) {
                    throw new DomainExceptions.StateConflictException("未分配病区，不能生成护理任务");
                }
                OrderValidationGuard.assertVerifyableItems(freshItems);
                validationGuard.assertAllergy(liveEncounter, current, freshItems, command.comment());
                OrderValidationGuard.assertSkinTest(freshItems);
                if (current.getStartTime() == null) {
                    // 存量种子/草稿开始时间为空时以校对时刻起算，避免先报开始时间掩盖过敏拦截结论。
                    current.setStartTime(AdmissionRules.utcNow(clock));
                }
                current.setStatus(OrderRules.ACTIVE);
                current.setVerifiedBy(nurseId);
                current.setVerifiedAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                materializer.materialize(current, liveEncounter, freshItems, actor);
                return queries.load(id);
            });
            notifyQuietly(List.of(actor.userId()), NotificationPort.TEMPLATE_NURSING_TASK,
                    Map.of("orderId", saved.orderId(), "status", saved.status()), saved.orderId());
            return saved;
        });
    }
    public Order reject(String orderId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = OrderValidationGuard.requireNurseRole();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        String reason = AdmissionRules.reason(command.reason());
        AdmissionRules.optionalVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-08:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.NurseIdentity nurse = validationGuard.nurseOf(actor);
            long nurseId = OrderValidationGuard.numericNurseId(nurse);
            nursePolicy.requireEligibleInpatientNurse(nurse.nurseId(), OrderRules.text(encounter.getAdmittingDepartmentId()));
            validationGuard.assertNurseWardScope(actor, encounter);
            OrderValidationGuard.assertRejectable(order, command);
            Order saved = write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                OrderValidationGuard.assertRejectable(current, command);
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
        AuthenticatedActor actor = OrderValidationGuard.requireDoctor();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        String reason = AdmissionRules.reason(command.reason());
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-05:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.DoctorBrief doctor = validationGuard.doctorOf(actor, encounter.getAdmittingDepartmentId());
            validationGuard.assertAuthorOrSenior(actor, order, doctor);
            OrderValidationGuard.assertStoppable(order);
            OrderRules.requireMatch(order.getVersion(), command.version());
            LocalDateTime effective = command.effectiveTime() == null
                    ? null
                    : OrderRules.utc(command.effectiveTime());
            return write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                OrderValidationGuard.assertStoppable(current);
                OrderRules.requireMatch(current.getVersion(), command.version());
                LocalDateTime stopTime = effective == null ? AdmissionRules.utcNow(clock) : effective;
                current.setStatus(OrderRules.STOPPED);
                current.setStopTime(stopTime);
                current.setStoppedBy(Long.valueOf(doctor.doctorId()));
                current.setStopReason(reason);
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                materializer.cancelOpenPlans(id, effective, OrderRules.actorId(actor));
                return queries.load(id);
            });
        });
    }
    public Order cancel(String orderId, String idempotencyKey, OrderCancelRequest command) {
        AuthenticatedActor actor = OrderValidationGuard.requireDoctor();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        String reason = AdmissionRules.reason(command.reason());
        OrderRules.requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "D-06:" + id, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.DoctorBrief doctor = validationGuard.doctorOf(actor, encounter.getAdmittingDepartmentId());
            validationGuard.assertAuthorOrSenior(actor, order, doctor);
            OrderValidationGuard.assertCancellable(order);
            OrderRules.requireMatch(order.getVersion(), command.version());
            return write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                OrderValidationGuard.assertCancellable(current);
                OrderRules.requireMatch(current.getVersion(), command.version());
                current.setStatus(OrderRules.CANCELLED);
                current.setCancelReason(reason);
                current.setCancelledAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                touchOrder(current);
                materializer.cancelItems(id, reason, OrderRules.actorId(actor));
                return queries.load(id);
            });
        });
    }
    private Order insertOrder(AuthenticatedActor actor, StaffPort.DoctorBrief doctor,
            InpatientEncounterEntity encounter, PreparedOrder prepared, List<PreparedItem> items) {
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
        order.setBypassReason(prepared.bypassReason());
        order.setCreatedBy(actorId);
        order.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(() -> {
                    order.setId(null);
                    order.setOrderNo(OrderRules.orderNo(clock.instant(), nodeToken, sequences.incrementAndGet()));
                }, () -> orderMapper.insert(order), order::getOrderNo, DUPLICATE_ORDER, DUPLICATE_ORDER);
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
            OrderExecutionMaterializer.insertRow(() -> itemMapper.insert(row), DUPLICATE_ITEM);
        }
        return queries.load(order.getId());
    }
    public Order recordSkinTest(String orderId, String itemId, String idempotencyKey, SkinTestResultRequest command) {
        AuthenticatedActor actor = OrderValidationGuard.requireNurseRole();
        if (command == null) { throw new DomainExceptions.ValidationException("请求体不能为空"); }
        long id = OrderRules.parseId(orderId, "医嘱编号");
        long itemKey = OrderRules.parseId(itemId, "医嘱明细编号");
        String result = command.result() == null ? "" : command.result().trim().toUpperCase(Locale.ROOT);
        if (!"NEGATIVE".equals(result) && !"POSITIVE".equals(result)) {
            throw new DomainExceptions.ValidationException("皮试结果只能选择阴性或阳性");
        }
        return idempotencyGuard.execute(actor.userId(), "D-SKIN:" + id + ":" + itemKey, idempotencyKey, canonical(command), () -> {
            flush();
            InpatientOrderEntity order = requireOrder(id);
            InpatientEncounterEntity encounter = requireEncounter(order.getEncounterId());
            StaffPort.NurseIdentity nurse = validationGuard.nurseOf(actor);
            nursePolicy.requireEligibleInpatientNurse(nurse.nurseId(), OrderRules.text(encounter.getAdmittingDepartmentId()));
            validationGuard.assertNurseWardScope(actor, encounter);
            OrderValidationGuard.assertSkinTestRecordable(order);
            OrderItemEntity item = requireOrderItem(id, itemKey);
            OrderValidationGuard.assertSkinTestItem(item);
            OrderRules.optionalMatch(item.getVersion(), command.version());
            return write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                OrderValidationGuard.assertSkinTestRecordable(current);
                OrderItemEntity fresh = requireOrderItem(id, itemKey);
                OrderValidationGuard.assertSkinTestItem(fresh);
                OrderRules.optionalMatch(fresh.getVersion(), command.version());
                fresh.setSkinTestRequired(1);
                fresh.setSkinTestResult(result);
                fresh.setSkinTestRecordedBy(OrderRules.actorId(actor));
                fresh.setSkinTestRecordedAt(AdmissionRules.utcNow(clock));
                fresh.setUpdatedBy(OrderRules.actorId(actor));
                touchItem(fresh);
                log.warn("皮试结果录入审计 orderId={} itemId={} result={} actor={}", id, itemKey, result, actor.userId());
                return queries.load(id);
            });
        });
    }
    private OrderItemEntity requireOrderItem(long orderId, long itemId) {
        OrderItemEntity item = itemMapper.selectById(itemId);
        if (item == null || !Objects.equals(item.getOrderId(), orderId)) {
            throw new DomainExceptions.ResourceNotFoundException("医嘱明细不存在");
        }
        return item;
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
            notifyQuietly(List.of(doctor.userId()), NotificationPort.TEMPLATE_NURSING_TASK,
                    Map.of("orderId", saved.orderId(), "status", saved.status(), "action", "ORDER_RETURNED"), saved.orderId());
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
    private void touchOrder(InpatientOrderEntity order) {
        PersistenceFailures.update(() -> orderMapper.updateById(order), DUPLICATE_ORDER);
    }
    private void touchItem(OrderItemEntity item) {
        PersistenceFailures.update(() -> itemMapper.updateById(item), DUPLICATE_ITEM);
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
}
