package com.carelink.inpatient.application.exam;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.exam.ExamModels.ExamExecutionRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

/**
 * Phase 5 住院检查/检验执行回写最小入口。
 *
 * <p>既有 SH-EXAM-05 只覆盖门诊 exam_order/exam_request（registration 模型，无 encounterId）；
 * 住院 EXAM/LAB 医嘱经校对拆解为 order_execution_plan + execution_task，此前只有护士任务
 * 完成能推进计划，医技侧结果无回写通道。本入口复用 SH-EXAM-05 的请求体与
 * {@code shen.exam:write} scope，按 planId 回写：ASSIGNED 记录分派、EXECUTING 置任务
 * IN_PROGRESS、DONE 置计划 EXECUTED + 任务 COMPLETED 并把结果写入任务 resultJson。
 * 不新增表；跨组正式契约编号待三组确认，暂以内部路径承载。
 */
@Service
public class InpatientExamExecutionService {

    private static final String SCOPE_SHEN_EXAM_WRITE = "shen.exam:write";
    private static final Set<String> TARGET_STATES = Set.of("ASSIGNED", "EXECUTING", "DONE");
    private static final Set<String> OPEN_PLAN_STATUSES = Set.of("PENDING", "TASK_CREATED");
    private static final Set<String> OPEN_ENCOUNTER_STATUSES = Set.of("IN_HOSPITAL", "PENDING_DISCHARGE");

    private final OrderExecutionPlanMapper planMapper;
    private final OrderItemMapper itemMapper;
    private final InpatientOrderMapper orderMapper;
    private final ExecutionTaskMapper taskMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public InpatientExamExecutionService(
            OrderExecutionPlanMapper planMapper,
            OrderItemMapper itemMapper,
            InpatientOrderMapper orderMapper,
            ExecutionTaskMapper taskMapper,
            InpatientEncounterMapper encounterMapper,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.planMapper = planMapper;
        this.itemMapper = itemMapper;
        this.orderMapper = orderMapper;
        this.taskMapper = taskMapper;
        this.encounterMapper = encounterMapper;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public record InpatientExamExecutionView(
            String planId,
            String encounterId,
            String orderId,
            String examState,
            String planStatus,
            String taskStatus
    ) {
    }

    public InpatientExamExecutionView internalExecution(
            String planId,
            String idempotencyKey,
            ExamExecutionRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireActor();
        if (!actor.isStaff() || !actor.hasScope(SCOPE_SHEN_EXAM_WRITE)) {
            throw new DomainExceptions.AccessDeniedForResourceException("缺少内部服务 scope");
        }
        long id = parseId(planId);
        String examState = validate(command);
        String body = canonical(command);
        return idempotencyGuard.execute(actor.userId(), "SH-EXAM-05-INPATIENT:" + id, idempotencyKey, body,
                () -> transactionTemplate.execute(status -> apply(actor, id, examState, command)));
    }

    private InpatientExamExecutionView apply(
            AuthenticatedActor actor, long planId, String examState, ExamExecutionRequest command) {
        sqlSession.flushStatements();
        sqlSession.clearCache();
        List<OrderExecutionPlanEntity> plans = planMapper.selectList(
                new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                        .eq(OrderExecutionPlanEntity::getId, planId)
                        .last("FOR UPDATE"));
        if (plans.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("住院检查执行计划不存在: " + planId);
        }
        OrderExecutionPlanEntity plan = plans.get(0);
        OrderItemEntity item = plan.getOrderItemId() == null ? null : itemMapper.selectById(plan.getOrderItemId());
        if (item == null || !("EXAM".equals(item.getItemType()) || "LAB".equals(item.getItemType()))) {
            throw new DomainExceptions.StateConflictException("该执行计划不是住院检查/检验医嘱，不能回写医技结果");
        }
        InpatientOrderEntity order = plan.getOrderId() == null ? null : orderMapper.selectById(plan.getOrderId());
        if (order == null || !"ACTIVE".equals(order.getStatus())) {
            throw new DomainExceptions.StateConflictException("医嘱未在执行中，不能回写医技结果");
        }
        InpatientEncounterEntity encounter = order.getEncounterId() == null
                ? null : encounterMapper.selectById(order.getEncounterId());
        if (encounter == null || !OPEN_ENCOUNTER_STATUSES.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("住院记录不在院，不能回写医技结果");
        }
        if (!OPEN_PLAN_STATUSES.contains(plan.getStatus())) {
            throw new DomainExceptions.StateConflictException("执行计划已终结，不能回写医技结果: " + plan.getStatus());
        }
        List<ExecutionTaskEntity> tasks = taskMapper.selectList(
                new LambdaQueryWrapper<ExecutionTaskEntity>()
                        .eq(ExecutionTaskEntity::getPlanId, planId)
                        .last("FOR UPDATE"));
        ExecutionTaskEntity task = tasks.isEmpty() ? null : tasks.get(0);
        Long actorId = actorId(actor);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        if ("DONE".equals(examState)) {
            plan.setStatus("EXECUTED");
            plan.setUpdatedBy(actorId);
            PersistenceFailures.update(() -> planMapper.updateById(plan), "执行计划已存在");
        }
        if (task != null) {
            switch (examState) {
                case "EXECUTING" -> {
                    if ("PENDING".equals(task.getStatus()) || "ASSIGNED".equals(task.getStatus())
                            || "DELAYED".equals(task.getStatus())) {
                        task.setStatus("IN_PROGRESS");
                        task.setStartedAt(now);
                    }
                }
                case "DONE" -> {
                    task.setStatus("COMPLETED");
                    task.setExecutedAt(now);
                }
                default -> {
                    // ASSIGNED 仅记录分派信息，不改任务状态（assignedNurseId 仍由护士长派工维护）。
                }
            }
            task.setResultJson(resultJson(command, examState));
            task.setUpdatedBy(actorId);
            PersistenceFailures.update(() -> taskMapper.updateById(task), "护理任务冲突");
        }
        return new InpatientExamExecutionView(
                Long.toString(planId),
                Long.toString(encounter.getId()),
                Long.toString(order.getId()),
                examState,
                plan.getStatus(),
                task == null ? null : task.getStatus()
        );
    }

    private String resultJson(ExamExecutionRequest command, String examState) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("source", "SH-EXAM-05-INPATIENT");
        node.put("examState", examState);
        putText(node, "equipmentId", command.equipmentId());
        putText(node, "assignReason", command.assignReason());
        putText(node, "examResult", command.examResult());
        putText(node, "resultFileId", command.resultFileId());
        putText(node, "finishTime", command.finishTime());
        putText(node, "executorDoctorId", command.executorDoctorId());
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("回写结果无法序列化");
        }
    }

    private static void putText(ObjectNode node, String field, String value) {
        if (value != null && !value.isBlank()) {
            node.put(field, value.trim());
        }
    }

    private static String validate(ExamExecutionRequest command) {
        if (command == null || command.examState() == null || command.examState().isBlank()) {
            throw new DomainExceptions.ValidationException("执行回写请求不能为空");
        }
        String examState = command.examState().trim();
        if (!TARGET_STATES.contains(examState)) {
            throw new DomainExceptions.ValidationException("examState 必须为 ASSIGNED、EXECUTING 或 DONE");
        }
        return examState;
    }

    private static long parseId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException("执行计划编号不能为空");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("执行计划编号格式错误");
        }
    }

    private static Long actorId(AuthenticatedActor actor) {
        try {
            return actor.userId() == null ? null : Long.valueOf(actor.userId().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String canonical(ExamExecutionRequest command) {
        try {
            return objectMapper.writeValueAsString(command);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
}
