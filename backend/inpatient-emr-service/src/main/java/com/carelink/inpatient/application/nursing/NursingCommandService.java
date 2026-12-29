package com.carelink.inpatient.application.nursing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.discharge.ChargeVoidPolicy;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingModels.TaskAssignRequest;
import com.carelink.inpatient.application.nursing.NursingModels.TaskCompleteRequest;
import com.carelink.inpatient.application.order.OrderDrugCatalog;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderModels.VersionedActionRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.nursing.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.NurseZoneEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.NursingTaskReassignHistoryEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.NurseZoneMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.NursingTaskReassignHistoryMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 护理任务写操作。角色校验在幂等门禁之前；会让同一事务继续的 400/403/409 在进入写事务前抛出。
 */
@Service
public class NursingCommandService {

    private static final String DUPLICATE_TASK = "护理任务冲突";
    private static final String DUPLICATE_PLAN = "执行计划已存在";
    private static final String DUPLICATE_ORDER = "医嘱编号冲突";
    private static final String DUPLICATE_CHARGE = "费用项已存在";

    private final ExecutionTaskMapper taskMapper;
    private com.carelink.inpatient.application.port.InpatientEncounterRepository encounterRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEncounterRepository(
            com.carelink.inpatient.application.port.InpatientEncounterRepository encounterRepository) {
        this.encounterRepository = encounterRepository;
    }
    private final OrderExecutionPlanMapper planMapper;
    private final InpatientOrderMapper orderMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final WardRepository wardRepository;
    private final NurseZoneMapper zoneMapper;
    private final NursingWorkloadService workload;
    private final StaffPort staffPort;
    private final InpatientNursePolicy nursePolicy;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final OrderItemMapper orderItemMapper;
    private final NursingTaskReassignHistoryMapper reassignHistoryMapper;

    @Autowired
    public NursingCommandService(
            ExecutionTaskMapper taskMapper,
            OrderExecutionPlanMapper planMapper,
            InpatientOrderMapper orderMapper,
            InpatientChargeItemMapper chargeMapper,
            WardRepository wardRepository,
            NurseZoneMapper zoneMapper,
            NursingWorkloadService workload,
            StaffPort staffPort,
            InpatientNursePolicy nursePolicy,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            OrderItemMapper orderItemMapper,
            NursingTaskReassignHistoryMapper reassignHistoryMapper
    ) {
        this.taskMapper = taskMapper;
        this.planMapper = planMapper;
        this.orderMapper = orderMapper;
        this.chargeMapper = chargeMapper;
        this.wardRepository = wardRepository;
        this.zoneMapper = zoneMapper;
        this.workload = workload;
        this.staffPort = staffPort;
        this.nursePolicy = nursePolicy;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.orderItemMapper = orderItemMapper;
        this.reassignHistoryMapper = reassignHistoryMapper;
    }

    /** 兼容既有单元测试直接构造（无明细/历史 mapper 时跳过皮试复检与改派历史落库）。 */
    public NursingCommandService(
            ExecutionTaskMapper taskMapper,
            OrderExecutionPlanMapper planMapper,
            InpatientOrderMapper orderMapper,
            InpatientChargeItemMapper chargeMapper,
            WardRepository wardRepository,
            NurseZoneMapper zoneMapper,
            NursingWorkloadService workload,
            StaffPort staffPort,
            InpatientNursePolicy nursePolicy,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this(taskMapper, planMapper, orderMapper, chargeMapper, wardRepository, zoneMapper, workload,
                staffPort, nursePolicy, idempotencyGuard, objectMapper, sqlSession, clock,
                transactionManager, null, null);
    }

    public ExecutionTask assign(String taskId, String idempotencyKey, TaskAssignRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        NursingRules.requireVersion(command.version());
        long id = NursingRules.parseId(taskId, "护理任务编号");
        long nurseId = resolveAssignNurseId(command.nurseId());
        String shift = NursingRules.oneOf(command.shiftCode(), NursingRules.SHIFTS, "班次");
        String reason = command.comment() == null || command.comment().isBlank()
                ? null : command.comment().trim();
        if (reason != null && reason.length() > 500) {
            throw new DomainExceptions.ValidationException("改派原因不能超过 500 字");
        }
        return idempotencyGuard.execute(actor.userId(), "E-02:" + id, idempotencyKey, canonical(command), () -> {
            String departmentId = previewAssign(actor, id, nurseId, command.version(), reason);
            return named(write(() -> applyAssign(actor, id, nurseId, shift, command.version(), reason, departmentId)));
        });
    }

    public ExecutionTask start(String taskId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.NURSE, RoleCode.HEAD_NURSE);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        NursingRules.requireVersion(command.version());
        long id = NursingRules.parseId(taskId, "护理任务编号");
        return idempotencyGuard.execute(actor.userId(), "E-03:" + id, idempotencyKey, canonical(command), () -> {
            ExecutablePreview preview = previewExecutable(actor, id, command.version(), NursingRules.STARTABLE, "当前状态不能开始护理任务");
            assertSkinTestNegative(requireTask(id));
            return named(write(() -> applyStart(actor, id, command.version(), preview)));
        });
    }

    public ExecutionTask complete(String taskId, String idempotencyKey, TaskCompleteRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.NURSE, RoleCode.HEAD_NURSE);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        NursingRules.requireVersion(command.version());
        String outcome = NursingRules.oneOf(command.status(), NursingRules.COMPLETE_STATUSES, "执行状态");
        String note = resolveNote(outcome, command.note());
        long id = NursingRules.parseId(taskId, "护理任务编号");
        return idempotencyGuard.execute(actor.userId(), "E-04:" + id, idempotencyKey, canonical(command), () -> {
            CompletePreview preview = previewComplete(actor, id, command.version(), outcome, note, command.result());
            return named(write(() -> applyComplete(actor, id, command.version(), outcome, note, command.result(), preview)));
        });
    }

    public ExecutionTask skip(String taskId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.NURSE, RoleCode.HEAD_NURSE);
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        NursingRules.requireVersion(command.version());
        String reason = AdmissionRules.reason(command.reason());
        long id = NursingRules.parseId(taskId, "护理任务编号");
        return idempotencyGuard.execute(actor.userId(), "E-05:" + id, idempotencyKey, canonical(command), () -> {
            ExecutablePreview preview = previewExecutable(actor, id, command.version(), NursingRules.SUBMITTABLE, "当前状态不能跳过护理任务");
            assertExpectedStatus(id, command.expectedStatus());
            return named(write(() -> applySkip(actor, id, command.version(), reason, command.expectedStatus(), preview)));
        });
    }

    /**
     * 派工护士编号解析：目录护士 ID（4011）与演示账号 ID（90005）指向同一护士时
     * 统一落目录 ID，避免按账号派工 404、任务与护士目录不一致。
     */
    private long resolveAssignNurseId(String rawNurseId) {
        long parsed = NursingRules.nurseKey(rawNurseId);
        try {
            staffPort.getNurse(Long.toString(parsed));
            return parsed;
        } catch (RuntimeException notInDirectory) {
            try {
                StaffPort.NurseIdentity identity = staffPort.getNurseByUser(Long.toString(parsed));
                if (identity != null && identity.nurseId() != null && !identity.nurseId().isBlank()) {
                    return NursingRules.nurseKey(identity.nurseId());
                }
            } catch (RuntimeException ignored) {
                // 落回原编号，由 previewAssign 的资格校验给出护士不存在错误
            }
            return parsed;
        }
    }

    /** 事务外预检（护士资格远程校验），返回预检科室供事务内本地复核。 */
    private String previewAssign(AuthenticatedActor actor, long id, long nurseId, Long version, String reason) {
        Loaded loaded = loadWritable(actor, id, version, NursingRules.ASSIGNABLE, "当前状态不能分派护理任务");
        nursePolicy.requireEligibleInpatientNurse(Long.toString(nurseId), departmentOf(loaded.ward()));
        assertReassignReason(loaded.task(), nurseId, reason);
        return departmentOf(loaded.ward());
    }

    /** 事务内本地复核：病区科室与预检时一致才可用预检结论，变化则提示刷新（不调远程）。 */
    private static void assertDepartmentUnchanged(Loaded loaded, String departmentId) {
        if (!java.util.Objects.equals(departmentOf(loaded.ward()), departmentId)) {
            throw new DomainExceptions.StateConflictException("护理任务所属科室已变化，请刷新后重试");
        }
    }

    /** D-12 改派（已有执行人且换人）必须填写原因并落历史；首次分派原因可空。 */
    private static void assertReassignReason(ExecutionTaskEntity task, long nurseId, String reason) {
        if (task.getAssignedNurseId() != null && task.getAssignedNurseId() != nurseId && reason == null) {
            throw new DomainExceptions.ValidationException("护理任务改派必须填写改派原因");
        }
    }

    private ExecutionTask applyAssign(
            AuthenticatedActor actor, long id, long nurseId, String shift, Long version, String reason,
            String departmentId) {
        Loaded loaded = loadWritable(actor, id, version, NursingRules.ASSIGNABLE, "当前状态不能分派护理任务");
        assertDepartmentUnchanged(loaded, departmentId);
        assertReassignReason(loaded.task(), nurseId, reason);
        workload.lockWard(loaded.task().getWardId());
        ExecutionTaskEntity task = loaded.task();
        Long previousNurse = task.getAssignedNurseId();
        String previousShift = task.getShiftCode();
        task.setAssignedNurseId(nurseId);
        task.setShiftCode(shift);
        if ("PENDING".equals(task.getStatus())) {
            task.setStatus("ASSIGNED");
        }
        task.setUpdatedBy(NursingRules.actorId(actor));
        touchTask(task);
        // D-12 分派/改派历史落库：原/新执行人、原/新班次、原因、操作者、时间。
        if (reassignHistoryMapper != null) {
            NursingTaskReassignHistoryEntity history = new NursingTaskReassignHistoryEntity();
            history.setVersion(0);
            history.setTaskId(task.getId());
            history.setEncounterId(task.getEncounterId());
            history.setFromNurseId(previousNurse);
            history.setToNurseId(nurseId);
            history.setFromShiftCode(previousShift);
            history.setToShiftCode(shift);
            history.setReason(reason);
            history.setOperatorId(NursingRules.actorId(actor));
            history.setCreatedBy(NursingRules.actorId(actor));
            history.setUpdatedBy(NursingRules.actorId(actor));
            reassignHistoryMapper.insert(history);
        }
        // 责任护士回填：首次派工且住院记录未设责任护士时同步，避免详情恒显示未分配。
        sqlSession.getMapper(InpatientEncounterMapper.class).update(null,
                new LambdaUpdateWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getId, task.getEncounterId())
                        .isNull(InpatientEncounterEntity::getPrimaryNurseId)
                        .set(InpatientEncounterEntity::getPrimaryNurseId, nurseId));
        refreshAssign(task, previousNurse, previousShift, actor);
        return present(task.getId());
    }

    /** 事务外预检结果：执行护士（远程资格校验结论）+ 预检科室，事务内只本地复核。 */
    private record ExecutablePreview(ActingNurse nurse, String departmentId) {
    }

    private ExecutablePreview previewExecutable(
            AuthenticatedActor actor,
            long id,
            Long version,
            java.util.Set<String> allowed,
            String message
    ) {
        Loaded loaded = loadWritable(actor, id, version, allowed, message);
        ActingNurse nurse = actingNurse(actor, loaded.ward());
        assertCanExecute(loaded.task(), nurse);
        return new ExecutablePreview(nurse, departmentOf(loaded.ward()));
    }

    /**
     * 皮试执行侧门禁（批次 A 遗留）：开始/完成给药前复检皮试阴性，
     * 不只靠校对时拦截——校对后皮试结果被改阳性/未录入时执行侧同样拦截。
     * 跳过/拒执/延迟不给药，不受此门禁阻断。
     */
    private void assertSkinTestNegative(ExecutionTaskEntity task) {
        if (orderItemMapper == null || task.getPlanId() == null) {
            return;
        }
        OrderExecutionPlanEntity plan = planMapper.selectById(task.getPlanId());
        if (plan == null || plan.getOrderItemId() == null) {
            return;
        }
        OrderItemEntity item = orderItemMapper.selectById(plan.getOrderItemId());
        if (item == null) {
            return;
        }
        boolean required = (item.getSkinTestRequired() != null && item.getSkinTestRequired() == 1)
                || OrderDrugCatalog.derive(item.getItemType(), item.getItemCode(), item.getItemName())
                        .skinTestRequired();
        if (!required) {
            return;
        }
        String result = item.getSkinTestResult() == null
                ? "" : item.getSkinTestResult().trim().toUpperCase(java.util.Locale.ROOT);
        if ("POSITIVE".equals(result)) {
            throw new DomainExceptions.StateConflictException(
                    "皮试阳性拦截：「" + item.getItemName() + "」皮试阳性，禁止执行，请通知医生更换药品");
        }
        if (!"NEGATIVE".equals(result)) {
            throw new DomainExceptions.StateConflictException(
                    "皮试待检拦截：「" + item.getItemName() + "」需皮试且结果未录入阴性，禁止执行");
        }
    }

    private ExecutionTask applyStart(AuthenticatedActor actor, long id, Long version, ExecutablePreview preview) {
        Loaded loaded = loadWritable(actor, id, version, NursingRules.STARTABLE, "当前状态不能开始护理任务");
        assertDepartmentUnchanged(loaded, preview.departmentId());
        ActingNurse nurse = preview.nurse();
        assertCanExecute(loaded.task(), nurse);
        assertSkinTestNegative(loaded.task());
        workload.lockWard(loaded.task().getWardId());
        ExecutionTaskEntity task = loaded.task();
        claim(task, nurse);
        task.setStatus("IN_PROGRESS");
        task.setStartedAt(AdmissionRules.utcNow(clock));
        task.setUpdatedBy(NursingRules.actorId(actor));
        touchTask(task);
        refreshCurrent(task, actor);
        return present(task.getId());
    }

    /** 事务外预检结果：执行护士 + 双核护士（远程资格校验结论）+ 预检科室。 */
    private record CompletePreview(ActingNurse nurse, Long checker, String departmentId) {
    }

    private CompletePreview previewComplete(
            AuthenticatedActor actor,
            long id,
            Long version,
            String outcome,
            String note,
            JsonNode result
    ) {
        Loaded loaded = loadWritable(actor, id, version, NursingRules.SUBMITTABLE, "当前状态不能提交护理任务");
        ActingNurse nurse = actingNurse(actor, loaded.ward());
        assertCanExecute(loaded.task(), nurse);
        if ("COMPLETED".equals(outcome) || "PARTIAL".equals(outcome)) {
            assertSkinTestNegative(loaded.task());
        }
        Long checker = resolveDoubleCheck(loaded.task(), outcome, result, nurse.id(), departmentOf(loaded.ward()));
        if (("PATIENT_REFUSED".equals(outcome) || "DELAYED".equals(outcome)) && note == null) {
            throw new DomainExceptions.ValidationException("该执行状态必须填写说明");
        }
        return new CompletePreview(nurse, checker, departmentOf(loaded.ward()));
    }

    private ExecutionTask applyComplete(
            AuthenticatedActor actor,
            long id,
            Long version,
            String outcome,
            String note,
            JsonNode result,
            CompletePreview preview
    ) {
        Loaded loaded = loadWritable(actor, id, version, NursingRules.SUBMITTABLE, "当前状态不能提交护理任务");
        assertDepartmentUnchanged(loaded, preview.departmentId());
        ActingNurse nurse = preview.nurse();
        assertCanExecute(loaded.task(), nurse);
        if ("COMPLETED".equals(outcome) || "PARTIAL".equals(outcome)) {
            assertSkinTestNegative(loaded.task());
        }
        // 双核结论用预检结果，事务内只本地复核高危/本人核对/单人例外（不调远程）。
        Long checker = preview.checker();
        boolean highRisk = loaded.task().getHighRisk() != null && loaded.task().getHighRisk() == 1;
        if (highRisk && ("COMPLETED".equals(outcome) || "PARTIAL".equals(outcome))) {
            if (checker == null && !soloAllowed(loaded.task().getWardId(), nurse.id())) {
                throw new DomainExceptions.ValidationException("高危操作需要第二名护士核对");
            }
            if (checker != null && checker == nurse.id()) {
                throw new DomainExceptions.ValidationException("高危操作不能由执行护士本人核对");
            }
        } else {
            checker = null;
        }
        workload.lockWard(loaded.task().getWardId());
        lockParentOrder(loaded.task());
        ExecutionTaskEntity task = reloadTask(id, version, NursingRules.SUBMITTABLE, "当前状态不能提交护理任务");
        assertCanExecute(task, nurse);
        claim(task, nurse);
        task.setStatus(outcome);
        task.setExecutionNote(note);
        task.setResultJson(ConfigJson.write(objectMapper, result));
        if (checker != null) {
            task.setDoubleCheckBy(checker);
            task.setDoubleCheckAt(AdmissionRules.utcNow(clock));
        }
        if (!"DELAYED".equals(outcome)) {
            task.setExecutedAt(AdmissionRules.utcNow(clock));
        }
        task.setUpdatedBy(NursingRules.actorId(actor));
        touchTask(task);
        linkPlan(task, outcome, actor);
        refreshCurrent(task, actor);
        return present(task.getId());
    }

    private ExecutionTask applySkip(AuthenticatedActor actor, long id, Long version, String reason,
            String expectedStatus, ExecutablePreview preview) {
        Loaded loaded = loadWritable(actor, id, version, NursingRules.SUBMITTABLE, "当前状态不能跳过护理任务");
        if (expectedStatus != null && !expectedStatus.isBlank() && !expectedStatus.equals(loaded.task().getStatus())) {
            throw new DomainExceptions.StateConflictException("护理任务状态已变化");
        }
        assertDepartmentUnchanged(loaded, preview.departmentId());
        ActingNurse nurse = preview.nurse();
        assertCanExecute(loaded.task(), nurse);
        workload.lockWard(loaded.task().getWardId());
        lockParentOrder(loaded.task());
        ExecutionTaskEntity task = reloadTask(id, version, NursingRules.SUBMITTABLE, "当前状态不能跳过护理任务");
        if (expectedStatus != null && !expectedStatus.isBlank() && !expectedStatus.equals(task.getStatus())) {
            throw new DomainExceptions.StateConflictException("护理任务状态已变化");
        }
        assertCanExecute(task, nurse);
        claim(task, nurse);
        task.setStatus("SKIPPED");
        task.setSkipReason(reason);
        task.setExecutedAt(AdmissionRules.utcNow(clock));
        task.setUpdatedBy(NursingRules.actorId(actor));
        touchTask(task);
        linkPlan(task, "SKIPPED", actor);
        refreshCurrent(task, actor);
        return present(task.getId());
    }

    private Loaded loadWritable(
            AuthenticatedActor actor,
            long id,
            Long version,
            java.util.Set<String> allowed,
            String message
    ) {
        refreshSession();
        ExecutionTaskEntity task = requireTask(id);
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, task.getWardId());
        if (!WardAccessGuard.canAccessLocalWard(actor, ward)) {
            // 病区未命中回落：任务指派护士本人或责任护士可操作；
            // 护士长 wardIds 未下发时管理本地 ACTIVE 病区，可派未分派任务（canAccessLocalWard 已放行）
            Long nurseId = com.carelink.inpatient.application.emr.ClinicalAccess
                    .resolveNurseId(actor, staffPort);
            boolean assigned = nurseId != null && nurseId.equals(task.getAssignedNurseId());
            boolean responsible = false;
            if (!assigned && encounterRepository != null && task.getEncounterId() != null) {
                var encounter = encounterRepository.selectById(task.getEncounterId());
                responsible = encounter != null && com.carelink.inpatient.application.emr.ClinicalAccess
                        .isResponsible(actor, encounter, staffPort);
            }
            if (!assigned && !responsible) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
            }
        }
        NursingRules.assertStatus(task, allowed, message);
        NursingRules.requireMatch(task.getVersion(), version);
        return new Loaded(task, ward);
    }

    private ActingNurse actingNurse(AuthenticatedActor actor, WardEntity ward) {
        StaffPort.NurseIdentity identity;
        try {
            identity = staffPort.getNurseByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
        if (identity == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的护士档案");
        }
        long nurseId = NursingRules.nurseKey(identity.nurseId());
        nursePolicy.requireEligibleInpatientNurse(Long.toString(nurseId), departmentOf(ward));
        return new ActingNurse(nurseId, actor.hasRole(RoleCode.HEAD_NURSE));
    }

    private void assertExpectedStatus(long id, String expectedStatus) {
        if (expectedStatus == null || expectedStatus.isBlank()) {
            return;
        }
        refreshSession();
        ExecutionTaskEntity current = requireTask(id);
        if (!expectedStatus.equals(current.getStatus())) {
            throw new DomainExceptions.StateConflictException("护理任务状态已变化");
        }
    }

    private static void assertCanExecute(ExecutionTaskEntity task, ActingNurse nurse) {
        if (task.getAssignedNurseId() != null
                && !task.getAssignedNurseId().equals(nurse.id())
                && !nurse.headNurse()) {
            throw new DomainExceptions.AccessDeniedForResourceException("不能执行其他护士的护理任务");
        }
    }

    private static void claim(ExecutionTaskEntity task, ActingNurse nurse) {
        if (task.getAssignedNurseId() == null) {
            task.setAssignedNurseId(nurse.id());
        }
    }

    private Long resolveDoubleCheck(ExecutionTaskEntity task, String outcome, JsonNode result, long executorId, String departmentId) {
        boolean highRisk = task.getHighRisk() != null && task.getHighRisk() == 1;
        if (!highRisk || (!"COMPLETED".equals(outcome) && !"PARTIAL".equals(outcome))) {
            return null;
        }
        String raw = doubleCheckText(result);
        if (raw == null) {
            if (!soloAllowed(task.getWardId(), executorId)) {
                throw new DomainExceptions.ValidationException("高危操作需要第二名护士核对");
            }
            return null;
        }
        long checker;
        try {
            checker = Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("双核护士编号格式错误");
        }
        if (checker == executorId) {
            throw new DomainExceptions.ValidationException("高危操作不能由执行护士本人核对");
        }
        nursePolicy.requireEligibleInpatientNurse(Long.toString(checker), departmentId);
        return checker;
    }

    private boolean soloAllowed(Long wardId, long nurseId) {
        if (wardId == null) {
            return false;
        }
        Long count = zoneMapper.selectCount(new LambdaQueryWrapper<NurseZoneEntity>()
                .eq(NurseZoneEntity::getWardId, wardId)
                .eq(NurseZoneEntity::getPrimaryNurseId, nurseId)
                .eq(NurseZoneEntity::getStatus, "ACTIVE")
                .eq(NurseZoneEntity::getAllowSoloHighRisk, 1));
        return count != null && count > 0;
    }

    private static String doubleCheckText(JsonNode result) {
        if (result == null || result.isNull() || !result.isObject()) {
            return null;
        }
        JsonNode node = result.get("doubleCheckBy");
        if (node == null || node.isNull()) {
            return null;
        }
        String text = node.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private static String resolveNote(String outcome, String note) {
        String text = note == null ? "" : note.trim();
        if (("PATIENT_REFUSED".equals(outcome) || "DELAYED".equals(outcome)) && text.isEmpty()) {
            throw new DomainExceptions.ValidationException("该执行状态必须填写说明");
        }
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() > 1000) {
            throw new DomainExceptions.ValidationException("执行说明不能超过 1000 字");
        }
        return text;
    }

    private void linkPlan(ExecutionTaskEntity task, String outcome, AuthenticatedActor actor) {
        if (task.getPlanId() == null || "DELAYED".equals(outcome)) {
            return;
        }
        OrderExecutionPlanEntity plan = reloadPlan(task.getPlanId());
        if ("COMPLETED".equals(outcome) || "PARTIAL".equals(outcome)) {
            plan.setStatus("EXECUTED");
        } else if ("PATIENT_REFUSED".equals(outcome) || "SKIPPED".equals(outcome)) {
            plan.setStatus("SKIPPED");
        } else {
            return;
        }
        plan.setUpdatedBy(NursingRules.actorId(actor));
        touchPlan(plan);
        if ("SKIPPED".equals(plan.getStatus())) {
            refund(plan.getId(), actor);
        }
        maybeCompleteOrder(plan.getOrderId(), actor);
    }

    /**
     * Phase 5：跳过/拒绝一次执行退该次费用（未执行不收费）。
     * UNBILLED 作废（VOID，不删行）；已提交/已结算不自动退、仅记录。延迟不走这里、不退费。
     */
    private void refund(Long planId, AuthenticatedActor actor) {
        List<InpatientChargeItemEntity> charges = chargeMapper.selectList(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getSourceType, "ORDER_ITEM")
                .eq(InpatientChargeItemEntity::getSourceId, planId));
        for (InpatientChargeItemEntity charge : charges) {
            if (ChargeVoidPolicy.apply(charge, "护理任务跳过未执行，作废该次费用",
                    NursingRules.actorId(actor)) != ChargeVoidPolicy.Outcome.UNCHANGED) {
                touchCharge(charge);
            }
        }
    }

    private void maybeCompleteOrder(Long orderId, AuthenticatedActor actor) {
        if (orderId == null) {
            return;
        }
        sqlSession.flushStatements();
        sqlSession.clearCache();
        List<OrderExecutionPlanEntity> plans = planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getOrderId, orderId)
                .last("FOR UPDATE"));
        if (plans.isEmpty()) {
            return;
        }
        for (OrderExecutionPlanEntity plan : plans) {
            if (!NursingRules.TERMINAL_PLANS.contains(plan.getStatus())) {
                return;
            }
        }
        InpatientOrderEntity order = lockOrder(orderId);
        if (order == null || !"ACTIVE".equals(order.getStatus())) {
            return;
        }
        order.setStatus("COMPLETED");
        order.setUpdatedBy(NursingRules.actorId(actor));
        touchOrder(order);
    }

    // 先不加锁读出医嘱编号，再锁父医嘱。计划行的 FOR UPDATE 放在医嘱锁之后，避免和停嘱的 order → plan 交叉。
    private void lockParentOrder(ExecutionTaskEntity task) {
        if (task.getPlanId() == null) {
            return;
        }
        OrderExecutionPlanEntity plan = planMapper.selectById(task.getPlanId());
        if (plan == null) {
            throw new DomainExceptions.StateConflictException("执行计划不存在");
        }
        if (plan.getOrderId() == null) {
            return;
        }
        if (lockOrder(plan.getOrderId()) == null) {
            throw new DomainExceptions.StateConflictException("医嘱不存在");
        }
    }

    private ExecutionTaskEntity reloadTask(
            long id,
            Long version,
            java.util.Set<String> allowed,
            String message
    ) {
        refreshSession();
        List<ExecutionTaskEntity> rows = taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("护理任务不存在");
        }
        ExecutionTaskEntity task = rows.get(0);
        NursingRules.assertStatus(task, allowed, message);
        NursingRules.requireMatch(task.getVersion(), version);
        return task;
    }

    private InpatientOrderEntity lockOrder(long orderId) {
        sqlSession.flushStatements();
        sqlSession.clearCache();
        List<InpatientOrderEntity> rows = orderMapper.selectList(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getId, orderId)
                .last("FOR UPDATE"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private OrderExecutionPlanEntity reloadPlan(long planId) {
        sqlSession.flushStatements();
        sqlSession.clearCache();
        List<OrderExecutionPlanEntity> rows = planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getId, planId)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.StateConflictException("执行计划不存在");
        }
        return rows.get(0);
    }

    private void refreshAssign(
            ExecutionTaskEntity task,
            Long previousNurse,
            String previousShift,
            AuthenticatedActor actor
    ) {
        LocalDate day = NursingRules.businessDate(task.getPlannedAt());
        Long actorId = NursingRules.actorId(actor);
        workload.refreshBucket(task.getWardId(), day, previousNurse, previousShift, actorId);
        if (sameBucket(previousNurse, previousShift, task.getAssignedNurseId(), task.getShiftCode())) {
            return;
        }
        workload.refreshBucket(task.getWardId(), day, task.getAssignedNurseId(), task.getShiftCode(), actorId);
    }

    private void refreshCurrent(ExecutionTaskEntity task, AuthenticatedActor actor) {
        LocalDate day = NursingRules.businessDate(task.getPlannedAt());
        workload.refreshBucket(
                task.getWardId(),
                day,
                task.getAssignedNurseId(),
                task.getShiftCode(),
                NursingRules.actorId(actor)
        );
    }

    private static boolean sameBucket(Long leftNurse, String leftShift, Long rightNurse, String rightShift) {
        return Objects.equals(leftNurse, rightNurse) && Objects.equals(leftShift, rightShift);
    }

    private ExecutionTask present(long id) {
        refreshSession();
        ExecutionTaskEntity saved = requireTask(id);
        return NursingViews.task(saved, null, objectMapper);
    }

    private ExecutionTask named(ExecutionTask task) {
        return new ExecutionTask(
                task.taskId(),
                task.planId(),
                task.encounterId(),
                task.wardId(),
                task.taskType(),
                task.title(),
                task.description(),
                task.assignedNurseId(),
                nurseName(task.assignedNurseId()),
                task.shiftCode(),
                task.plannedAt(),
                task.status(),
                task.highRisk(),
                task.doubleCheckBy(),
                task.doubleCheckAt(),
                task.points(),
                task.startedAt(),
                task.executedAt(),
                task.executionNote(),
                task.result(),
                task.skipReason(),
                task.version()
        );
    }

    private String nurseName(String nurseId) {
        if (nurseId == null || nurseId.isBlank()) {
            return null;
        }
        try {
            StaffPort.NurseBrief nurse = staffPort.getNurse(nurseId);
            if (nurse == null || nurse.nurseName() == null || nurse.nurseName().isBlank()) {
                return null;
            }
            return nurse.nurseName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private ExecutionTaskEntity requireTask(long id) {
        ExecutionTaskEntity task = taskMapper.selectById(id);
        if (task == null) {
            throw new DomainExceptions.ResourceNotFoundException("护理任务不存在");
        }
        return task;
    }

    private static String departmentOf(WardEntity ward) {
        return ward.getDepartmentId() == null ? null : Long.toString(ward.getDepartmentId());
    }

    private void touchTask(ExecutionTaskEntity task) {
        PersistenceFailures.update(() -> taskMapper.updateById(task), DUPLICATE_TASK);
    }

    private void touchPlan(OrderExecutionPlanEntity plan) {
        PersistenceFailures.update(() -> planMapper.updateById(plan), DUPLICATE_PLAN);
    }

    private void touchOrder(InpatientOrderEntity order) {
        PersistenceFailures.update(() -> orderMapper.updateById(order), DUPLICATE_ORDER);
    }

    private void touchCharge(InpatientChargeItemEntity charge) {
        PersistenceFailures.update(() -> chargeMapper.updateById(charge), DUPLICATE_CHARGE);
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private void refreshSession() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private record Loaded(ExecutionTaskEntity task, WardEntity ward) {
    }

    private record ActingNurse(long id, boolean headNurse) {
    }
}
