package com.carelink.inpatient.application.order;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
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
import com.carelink.inpatient.application.nursing.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.application.port.WardRepository;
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
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
@Service
public class OrderCommandService {
    private static final Logger log = LoggerFactory.getLogger(OrderCommandService.class);
    private final OrderValidationGuard validationGuard;
    private final OrderCommandWriter writer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCompensationEnqueuer(
            com.carelink.inpatient.application.compensation.CompensationEnqueuer compensationEnqueuer) {
        this.writer.setCompensationEnqueuer(compensationEnqueuer);
    }
    private final OrderExecutionMaterializer materializer;
    private final OrderQueryService queries;
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper itemMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final NotificationPort notificationPort;
    private final InpatientNursePolicy nursePolicy;
    private final IdempotencyGuard idempotencyGuard;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();
    public OrderCommandService(
            InpatientOrderMapper orderMapper, OrderItemMapper itemMapper, OrderExecutionPlanMapper planMapper,
            ExecutionTaskMapper taskMapper, InpatientChargeItemMapper chargeMapper, InpatientEncounterRepository encounterRepository,
            OrderQueryService queries, StaffPort staffPort, PatientPort patientPort, NotificationPort notificationPort,
            InpatientNursePolicy nursePolicy, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper,
            SqlSession sqlSession, Clock clock, InsuranceSplitService insuranceSplit,
            PlatformTransactionManager transactionManager, WardRepository wardRepository, DoctorAssignmentMapper doctorAssignmentMapper
    ) {
        this(new OrderValidationGuard(patientPort, chargeMapper, objectMapper, wardRepository, doctorAssignmentMapper, staffPort),
                new OrderExecutionMaterializer(itemMapper, planMapper, taskMapper, chargeMapper, insuranceSplit, sqlSession),
                queries, orderMapper, itemMapper, planMapper, encounterRepository, notificationPort,
                nursePolicy, idempotencyGuard, clock, transactionManager);
    }
    @Autowired
    public OrderCommandService(
            OrderValidationGuard validationGuard, OrderExecutionMaterializer materializer, OrderQueryService queries,
            InpatientOrderMapper orderMapper, OrderItemMapper itemMapper, OrderExecutionPlanMapper planMapper,
            InpatientEncounterRepository encounterRepository, NotificationPort notificationPort, InpatientNursePolicy nursePolicy,
            IdempotencyGuard idempotencyGuard, Clock clock, PlatformTransactionManager transactionManager
    ) {
        this.validationGuard = validationGuard;
        this.writer = new OrderCommandWriter(orderMapper, itemMapper, notificationPort,
                validationGuard.staffPort, clock);
        this.materializer = materializer;
        this.queries = queries;
        this.orderMapper = orderMapper;
        this.itemMapper = itemMapper;
        this.encounterRepository = encounterRepository;
        this.notificationPort = notificationPort;
        this.nursePolicy = nursePolicy;
        this.idempotencyGuard = idempotencyGuard;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.objectMapper = validationGuard.objectMapper;
        this.sqlSession = materializer.sqlSession;
    }

    /** 关键写操作审计（可选注入：手动构造的单测可缺省，生产由 Spring 注入；审计失败不阻断主流程）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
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
            // 视图组装含远程查名，事务只返回医嘱 id，事务外再 load（事务内 Feign 清零）。
            long createdId = write(() -> {
                // 事务内复检门禁事实（欠费/住院状态可能已变化），以复检结论落库。
                InpatientEncounterEntity fresh = requireEncounter(encounterKey);
                PreparedOrder rechecked = validationGuard.evaluateGates(actor, fresh, prepared, command);
                return writer.insertOrder(actor, doctor, fresh, rechecked, items);
            });
            return queries.load(createdId);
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
            PatientPort.AllergyProfile allergyPrecheck =
                    validationGuard.assertAllergy(encounter, order, itemsOf(id), command.comment());
            write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                InpatientEncounterEntity liveEncounter = requireEncounter(current.getEncounterId());
                OrderValidationGuard.assertStatus(current, OrderRules.DRAFT, "只有草稿可以提交校对");
                OrderRules.requireMatch(current.getVersion(), command.version());
                // 事务内本地过敏复检（本地档案优先，无档案回退预检），不在事务内调远程。
                validationGuard.assertAllergyLocal(liveEncounter, current, itemsOf(id), command.comment(), allergyPrecheck);
                current.setStatus(OrderRules.PENDING_VERIFY);
                current.setSubmittedAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                writer.touchOrder(current);
                return Boolean.TRUE;
            });
            auditRecorder.record("ORDER_SUBMIT", "ORDER", id);
            return queries.load(id);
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
            validationGuard.assertNurseWardScope(actor, encounter, nurseId);
            OrderValidationGuard.assertStatus(order, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以校对通过");
            OrderRules.requireMatch(order.getVersion(), command.version());
            if (encounter.getWardId() == null) {
                throw new DomainExceptions.StateConflictException("未分配病区，不能生成护理任务");
            }
            OrderValidationGuard.assertVerifyableItems(itemsOf(id));
            PatientPort.AllergyProfile allergyPrecheck =
                    validationGuard.assertAllergy(encounter, order, itemsOf(id), command.comment());
            OrderValidationGuard.assertSkinTest(itemsOf(id));
            write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                InpatientEncounterEntity liveEncounter = requireEncounter(current.getEncounterId());
                List<OrderItemEntity> freshItems = itemsOf(id);
                OrderValidationGuard.assertStatus(current, OrderRules.PENDING_VERIFY, "只有待校对医嘱可以校对通过");
                OrderRules.requireMatch(current.getVersion(), command.version());
                if (liveEncounter.getWardId() == null) {
                    throw new DomainExceptions.StateConflictException("未分配病区，不能生成护理任务");
                }
                OrderValidationGuard.assertVerifyableItems(freshItems);
                validationGuard.assertAllergyLocal(liveEncounter, current, freshItems, command.comment(), allergyPrecheck);
                OrderValidationGuard.assertSkinTest(freshItems);
                if (current.getStartTime() == null) {
                    // 存量种子/草稿开始时间为空时以校对时刻起算，避免先报开始时间掩盖过敏拦截结论。
                    current.setStartTime(AdmissionRules.utcNow(clock));
                }
                current.setStatus(OrderRules.ACTIVE);
                current.setVerifiedBy(nurseId);
                current.setVerifiedAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                writer.touchOrder(current);
                materializer.materialize(current, liveEncounter, freshItems, actor);
                return Boolean.TRUE;
            });
            Order saved = queries.load(id);
            writer.notifyQuietly(List.of(actor.userId()), NotificationPort.TEMPLATE_NURSING_TASK,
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
            validationGuard.assertNurseWardScope(actor, encounter, nurseId);
            OrderValidationGuard.assertRejectable(order, command);
            write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                OrderValidationGuard.assertRejectable(current, command);
                current.setStatus(OrderRules.RETURNED);
                current.setRejectedBy(nurseId);
                current.setRejectedAt(AdmissionRules.utcNow(clock));
                current.setRejectReason(reason);
                current.setUpdatedBy(OrderRules.actorId(actor));
                writer.touchOrder(current);
                return Boolean.TRUE;
            });
            Order saved = queries.load(id);
            writer.notifyOrderingDoctor(order, encounter, saved);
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
            write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                OrderValidationGuard.assertStoppable(current);
                OrderRules.requireMatch(current.getVersion(), command.version());
                LocalDateTime stopTime = effective == null ? AdmissionRules.utcNow(clock) : effective;
                current.setStatus(OrderRules.STOPPED);
                current.setStopTime(stopTime);
                current.setStoppedBy(Long.valueOf(doctor.doctorId()));
                current.setStopReason(reason);
                current.setUpdatedBy(OrderRules.actorId(actor));
                writer.touchOrder(current);
                materializer.cancelOpenPlans(id, effective, OrderRules.actorId(actor));
                return Boolean.TRUE;
            });
            return queries.load(id);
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
            write(() -> {
                InpatientOrderEntity current = requireOrder(id);
                OrderValidationGuard.assertCancellable(current);
                OrderRules.requireMatch(current.getVersion(), command.version());
                current.setStatus(OrderRules.CANCELLED);
                current.setCancelReason(reason);
                current.setCancelledAt(AdmissionRules.utcNow(clock));
                current.setUpdatedBy(OrderRules.actorId(actor));
                writer.touchOrder(current);
                materializer.cancelItems(id, reason, OrderRules.actorId(actor));
                return Boolean.TRUE;
            });
            return queries.load(id);
        });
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
            validationGuard.assertNurseWardScope(actor, encounter,
                    OrderValidationGuard.numericNurseId(nurse));
            OrderValidationGuard.assertSkinTestRecordable(order);
            OrderItemEntity item = requireOrderItem(id, itemKey);
            OrderValidationGuard.assertSkinTestItem(item);
            OrderRules.optionalMatch(item.getVersion(), command.version());
            write(() -> {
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
                writer.touchItem(fresh);
                log.warn("皮试结果录入审计 orderId={} itemId={} result={} actor={}", id, itemKey, result, actor.userId());
                return Boolean.TRUE;
            });
            return queries.load(id);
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
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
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
