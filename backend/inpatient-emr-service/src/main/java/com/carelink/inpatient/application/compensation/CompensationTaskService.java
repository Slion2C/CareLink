package com.carelink.inpatient.application.compensation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.common.AuditRecorder;
import com.carelink.inpatient.application.discharge.DischargeService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.exam.ExamCancelService;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.OutpatientSyncRetryPort;
import com.carelink.inpatient.infrastructure.integration.OutboundCallBudget;
import com.carelink.inpatient.infrastructure.persistence.entity.CompensationTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CompensationTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用补偿 outbox 执行（V19）：归档上传/出院退款/检查退款/通知四类部分失败
 * 按指数退避重试（1,2,4,8... 分钟，上限 240 分钟），超限转 FAILED 死信并打
 * error 告警日志待人工核查。抢占走状态+版本 CAS，多实例同扫只有一个执行；
 * RUNNING 超时（执行实例崩溃）由扫描回收回 PENDING。每任务独立出站预算。
 *
 * <p>存量恢复扫描：无补偿单的历史卡死行（PENDING_UPLOAD 归档、REFUND_PENDING
 * 费用所属出院、STOPPED 检查单、叫号队列未同步条目）由
 * {@link #enqueueStaleRecoveries} 补落单，之后统一走 outbox 重试/退避/死信。
 * 死信（FAILED）不自动复活：管理员经 {@link #reviveDeadLetter} 人工复活
 * （ADMIN 权限 + 审计），扫描遇死信只 error 告警不重复入队静默吞掉。</p>
 */
@Service
public class CompensationTaskService {

    private static final Logger log = LoggerFactory.getLogger(CompensationTaskService.class);
    static final int MAX_ATTEMPTS = 8;
    private static final Duration TASK_BUDGET = Duration.ofSeconds(60);
    private static final Duration RUNNING_STALE_AFTER = Duration.ofMinutes(10);

    private final CompensationTaskMapper taskMapper;
    private final CompensationEnqueuer enqueuer;
    private final EmrArchiveService archiveService;
    private final DischargeService dischargeService;
    private final ExamCancelService examCancelService;
    private final NotificationPort notificationPort;
    private final EmrArchiveMapper archiveMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final InpatientDischargeMapper dischargeMapper;
    private final ExamOrderMapper examOrderMapper;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final org.springframework.beans.factory.ObjectProvider<OutpatientSyncRetryPort> outpatientSyncRetry;
    /** 叫号队列存量扫描用（可选注入：手动构造单测缺省时跳过该类扫描）。 */
    private org.springframework.jdbc.core.JdbcTemplate jdbc;
    private AuditRecorder auditRecorder = AuditRecorder.noop();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJdbcTemplate(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 死信复活审计（可选注入，仿 DischargeService 模式；审计失败不阻断复活）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditRecorder(AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder == null ? AuditRecorder.noop() : auditRecorder;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CompensationTaskService(
            CompensationTaskMapper taskMapper,
            CompensationEnqueuer enqueuer,
            EmrArchiveService archiveService,
            DischargeService dischargeService,
            ExamCancelService examCancelService,
            NotificationPort notificationPort,
            EmrArchiveMapper archiveMapper,
            InpatientChargeItemMapper chargeMapper,
            InpatientDischargeMapper dischargeMapper,
            ExamOrderMapper examOrderMapper,
            ObjectMapper objectMapper,
            Clock clock,
            org.springframework.beans.factory.ObjectProvider<OutpatientSyncRetryPort> outpatientSyncRetry
    ) {
        this.taskMapper = taskMapper;
        this.enqueuer = enqueuer;
        this.archiveService = archiveService;
        this.dischargeService = dischargeService;
        this.examCancelService = examCancelService;
        this.notificationPort = notificationPort;
        this.archiveMapper = archiveMapper;
        this.chargeMapper = chargeMapper;
        this.dischargeMapper = dischargeMapper;
        this.examOrderMapper = examOrderMapper;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.outpatientSyncRetry = outpatientSyncRetry;
    }

    /** 单测/无 joint 门诊适配器时：门诊同步补偿任务执行时按失败退避（可见，不假绿）。 */
    public CompensationTaskService(
            CompensationTaskMapper taskMapper,
            CompensationEnqueuer enqueuer,
            EmrArchiveService archiveService,
            DischargeService dischargeService,
            ExamCancelService examCancelService,
            NotificationPort notificationPort,
            EmrArchiveMapper archiveMapper,
            InpatientChargeItemMapper chargeMapper,
            InpatientDischargeMapper dischargeMapper,
            ExamOrderMapper examOrderMapper,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this(taskMapper, enqueuer, archiveService, dischargeService, examCancelService,
                notificationPort, archiveMapper, chargeMapper, dischargeMapper, examOrderMapper,
                objectMapper, clock, null);
    }

    /** 指数退避分钟数：1,2,4,8,16,32,64,128，上限 240。 */
    public static long backoffMinutes(int attempts) {
        int exponent = Math.max(0, Math.min(attempts - 1, 10));
        return Math.min(240L, 1L << exponent);
    }

    /** 存量卡死行补落补偿单，返回本次新落单尝试数（去重键保证不重复）。 */
    public int enqueueStaleRecoveries(Duration staleAfter, int limit) {
        LocalDateTime cutoff = now().minus(staleAfter);
        int capped = Math.max(1, Math.min(limit, 200));
        int enqueued = 0;
        List<EmrArchiveEntity> archives = archiveMapper.selectList(
                new LambdaQueryWrapper<EmrArchiveEntity>()
                        .eq(EmrArchiveEntity::getStatus, "PENDING_UPLOAD")
                        .le(EmrArchiveEntity::getUpdatedAt, cutoff)
                        .orderByAsc(EmrArchiveEntity::getUpdatedAt)
                        .last("LIMIT " + capped));
        for (EmrArchiveEntity archive : archives) {
            enqueuer.enqueueArchiveUpload(archive.getId(),
                    archive.getArchivedBy() == null ? 0L : archive.getArchivedBy());
            enqueued++;
        }
        List<InpatientChargeItemEntity> refundPending = chargeMapper.selectList(
                new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getStatus, "REFUND_PENDING")
                        .le(InpatientChargeItemEntity::getUpdatedAt, cutoff)
                        .orderByAsc(InpatientChargeItemEntity::getUpdatedAt)
                        .last("LIMIT " + capped));
        java.util.Set<Long> encounterIds = new java.util.LinkedHashSet<>();
        refundPending.forEach(charge -> encounterIds.add(charge.getEncounterId()));
        for (Long encounterId : encounterIds) {
            InpatientDischargeEntity discharge = dischargeMapper.selectOne(
                    new LambdaQueryWrapper<InpatientDischargeEntity>()
                            .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                            .last("LIMIT 1"));
            if (discharge != null && !"CANCELLED".equals(discharge.getStatus())) {
                String reason = discharge.getCancelReason() != null && !discharge.getCancelReason().isBlank()
                        ? discharge.getCancelReason() : discharge.getLastCancelReason();
                long actorId = discharge.getLastCancelledBy() == null ? 0L : discharge.getLastCancelledBy();
                enqueuer.enqueueRefundDischarge(discharge.getId(), actorId, reason);
                enqueued++;
            }
        }
        List<ExamOrderEntity> stopped = examOrderMapper.selectList(
                new LambdaQueryWrapper<ExamOrderEntity>()
                        .eq(ExamOrderEntity::getCancelState, "STOPPED")
                        .le(ExamOrderEntity::getUpdatedAt, cutoff)
                        .orderByAsc(ExamOrderEntity::getUpdatedAt)
                        .last("LIMIT " + capped));
        for (ExamOrderEntity order : stopped) {
            enqueuer.enqueueRefundExam(order.getId());
            enqueued++;
        }
        enqueued += enqueueOutpatientQueueSyncRecoveries(staleAfter, capped);
        return enqueued;
    }

    /**
     * 叫号队列存量扫描：check_in_synced=0（已签到/叫号/过号）或
     * complete_synced=0（已完成接诊）的条目补入队同步补偿，覆盖入队瞬间
     * 进程崩溃/落单失败丢失的窗口。RESERVED 未签到不同步；VISITED 只补
     * 完成同步（其重试同时收敛签到标记）。已有 PENDING/RUNNING 任务跳过；
     * DONE 任务经 enqueuer 复活重跑；FAILED 死信不重复入队被吞——error
     * 告警待管理员复活。返回本次补入队/复活尝试数。
     */
    public int enqueueOutpatientQueueSyncRecoveries(Duration staleAfter, int limit) {
        if (jdbc == null) {
            return 0;
        }
        int capped = Math.max(1, Math.min(limit, 200));
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList("""
                    SELECT registration_id, doctor_id, status, check_in_synced, complete_synced
                    FROM outpatient_call_queue
                    WHERE updated_at <= ?
                      AND ((check_in_synced = 0 AND status IN ('CHECKED_IN', 'IN_PROGRESS', 'SKIPPED'))
                        OR (complete_synced = 0 AND status = 'VISITED'))
                    ORDER BY updated_at ASC
                    LIMIT ?
                    """, java.sql.Timestamp.valueOf(now().minus(staleAfter)), capped);
        } catch (RuntimeException ex) {
            log.warn("叫号队列存量扫描失败，下轮重试: {}", ex.getMessage());
            return 0;
        }
        if (rows.isEmpty()) {
            return 0;
        }
        // H2 返回大写列名、MySQL 按 SQL 原样：统一小写键再取值。
        rows = rows.stream().map(row -> {
            Map<String, Object> normalized = new LinkedHashMap<>();
            row.forEach((key, value) -> normalized.put(key.toLowerCase(java.util.Locale.ROOT), value));
            return normalized;
        }).toList();
        // 批量查已有任务状态，避免逐行 selectOne 与死信被 dedupe 静默吞。
        List<String> dedupeKeys = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            dedupeKeys.addAll(outpatientDedupeKeys(row));
        }
        Map<String, String> statusByKey = new LinkedHashMap<>();
        for (CompensationTaskEntity existing : taskMapper.selectList(
                new LambdaQueryWrapper<CompensationTaskEntity>()
                        .in(CompensationTaskEntity::getDedupeKey, dedupeKeys))) {
            statusByKey.put(existing.getDedupeKey(), existing.getStatus());
        }
        int enqueued = 0;
        for (Map<String, Object> row : rows) {
            String registrationId = String.valueOf(row.get("registration_id"));
            String doctorId = row.get("doctor_id") == null ? "" : String.valueOf(row.get("doctor_id"));
            boolean visited = "VISITED".equals(row.get("status"));
            if (!visited && !synced(row.get("check_in_synced"))) {
                enqueued += enqueueOutpatientSyncUnlessCovered(
                        "outpatient-check-in-sync:" + registrationId, statusByKey,
                        () -> enqueuer.enqueueCheckInSync(registrationId, doctorId, doctorId));
            }
            if (visited && !synced(row.get("complete_synced"))) {
                enqueued += enqueueOutpatientSyncUnlessCovered(
                        "outpatient-visit-complete-sync:" + registrationId, statusByKey,
                        () -> enqueuer.enqueueVisitCompleteSync(registrationId, doctorId, doctorId));
            }
        }
        return enqueued;
    }

    private static List<String> outpatientDedupeKeys(Map<String, Object> row) {
        String registrationId = String.valueOf(row.get("registration_id"));
        return "VISITED".equals(row.get("status"))
                ? List.of("outpatient-visit-complete-sync:" + registrationId)
                : List.of("outpatient-check-in-sync:" + registrationId);
    }

    private static boolean synced(Object flag) {
        return flag instanceof Number number && number.intValue() != 0;
    }

    private int enqueueOutpatientSyncUnlessCovered(
            String dedupeKey, Map<String, String> statusByKey, Runnable enqueue) {
        String status = statusByKey.get(dedupeKey);
        if ("PENDING".equals(status) || "RUNNING".equals(status)) {
            return 0; // 已有待重试任务覆盖，不重复入队
        }
        if ("FAILED".equals(status)) {
            // 死信不自动复活（防无限重试），也不重复入队被 dedupe 静默吞：
            // 每轮 error 告警，管理员核查后经复活入口处理。
            log.error("叫号同步补偿死信待人工复活 dedupeKey={}（管理员经补偿死信复活入口处理）", dedupeKey);
            return 0;
        }
        enqueue.run(); // 无任务新建；DONE 由 enqueuer 复活重跑
        return 1;
    }

    /** 死信管理视图：不透出 payloadJson 全文，只给定位与状态字段。 */
    public record CompensationTaskView(
            String id, String taskType, String dedupeKey, String status,
            Integer attempts, String lastError,
            LocalDateTime nextRetryAt, LocalDateTime updatedAt) {
    }

    private static CompensationTaskView toView(CompensationTaskEntity task) {
        return new CompensationTaskView(
                task.getId() == null ? null : Long.toString(task.getId()),
                task.getTaskType(), task.getDedupeKey(), task.getStatus(),
                task.getAttempts(), task.getLastError(),
                task.getNextRetryAt(), task.getUpdatedAt());
    }

    /** 死信列表（ADMIN）：供管理入口定位待复活任务。 */
    public List<CompensationTaskView> listDeadLetters(int limit) {
        ActorContext.requireRole(RoleCode.ADMIN);
        return taskMapper.selectList(new LambdaQueryWrapper<CompensationTaskEntity>()
                        .eq(CompensationTaskEntity::getStatus, "FAILED")
                        .orderByAsc(CompensationTaskEntity::getUpdatedAt)
                        .last("LIMIT " + Math.max(1, Math.min(limit, 200))))
                .stream().map(CompensationTaskService::toView).toList();
    }

    /**
     * 死信复活（ADMIN + 审计）：FAILED → PENDING，重置重试计数与下次重试
     * 时间（立即到期），清 lastError；CAS 条件更新防并发复活/与执行器抢占。
     * 非死信状态拒绝（状态冲突），不存在报未找到。
     */
    public CompensationTaskView reviveDeadLetter(long taskId) {
        var actor = ActorContext.requireRole(RoleCode.ADMIN);
        CompensationTaskEntity task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new DomainExceptions.ResourceNotFoundException("补偿任务不存在: " + taskId);
        }
        if (!"FAILED".equals(task.getStatus())) {
            throw new DomainExceptions.StateConflictException(
                    "补偿任务不是死信状态，不能复活（当前状态 " + task.getStatus() + "）");
        }
        int version = task.getVersion() == null ? 0 : task.getVersion();
        LocalDateTime reviveAt = now();
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<CompensationTaskEntity>()
                .eq(CompensationTaskEntity::getId, taskId)
                .eq(CompensationTaskEntity::getStatus, "FAILED")
                .eq(CompensationTaskEntity::getVersion, version)
                .set(CompensationTaskEntity::getStatus, "PENDING")
                .set(CompensationTaskEntity::getAttempts, 0)
                .set(CompensationTaskEntity::getLastError, null)
                .set(CompensationTaskEntity::getNextRetryAt, reviveAt)
                .set(CompensationTaskEntity::getVersion, version + 1)
                .set(CompensationTaskEntity::getUpdatedAt, reviveAt));
        if (updated != 1) {
            throw new DomainExceptions.StateConflictException("补偿任务已被其他操作更新，请刷新后重试");
        }
        task.setStatus("PENDING");
        task.setAttempts(0);
        task.setLastError(null);
        task.setNextRetryAt(reviveAt);
        task.setVersion(version + 1);
        task.setUpdatedAt(reviveAt);
        auditRecorder.record("COMPENSATION_REVIVE", "COMPENSATION_TASK", taskId);
        log.info("补偿死信已复活 taskId={} type={} dedupeKey={} actor={}",
                taskId, task.getTaskType(), task.getDedupeKey(), actor.userId());
        return toView(task);
    }

    /** 重试到期 PENDING 任务，返回本次完成条数。 */
    public int retryPending(int limit) {
        reclaimStaleRunning();
        List<CompensationTaskEntity> due = taskMapper.selectList(
                new LambdaQueryWrapper<CompensationTaskEntity>()
                        .eq(CompensationTaskEntity::getStatus, "PENDING")
                        .le(CompensationTaskEntity::getNextRetryAt, now())
                        .orderByAsc(CompensationTaskEntity::getNextRetryAt)
                        .last("LIMIT " + Math.max(1, Math.min(limit, 500))));
        int done = 0;
        for (CompensationTaskEntity task : due) {
            if (attempt(task)) {
                done++;
            }
        }
        return done;
    }

    /** 死信数量（扫描告警用）。 */
    public long deadLetterCount() {
        Long count = taskMapper.selectCount(new LambdaQueryWrapper<CompensationTaskEntity>()
                .eq(CompensationTaskEntity::getStatus, "FAILED"));
        return count == null ? 0L : count;
    }

    boolean attempt(CompensationTaskEntity task) {
        if (!claim(task)) {
            return false;
        }
        try (OutboundCallBudget.Scope ignored = OutboundCallBudget.begin(TASK_BUDGET)) {
            dispatch(task);
            finish(task, "DONE", null);
            return true;
        } catch (RuntimeException ex) {
            recordFailure(task, ex);
            return false;
        }
    }

    private boolean claim(CompensationTaskEntity task) {
        int version = task.getVersion() == null ? 0 : task.getVersion();
        int updated = taskMapper.update(null, new LambdaUpdateWrapper<CompensationTaskEntity>()
                .eq(CompensationTaskEntity::getId, task.getId())
                .eq(CompensationTaskEntity::getStatus, "PENDING")
                .eq(CompensationTaskEntity::getVersion, version)
                .set(CompensationTaskEntity::getStatus, "RUNNING")
                .set(CompensationTaskEntity::getVersion, version + 1)
                .set(CompensationTaskEntity::getUpdatedAt, now()));
        if (updated == 1) {
            task.setVersion(version + 1);
            task.setStatus("RUNNING");
            return true;
        }
        return false;
    }

    private void dispatch(CompensationTaskEntity task) {
        JsonNode payload;
        try {
            payload = objectMapper.readTree(task.getPayloadJson());
        } catch (Exception ex) {
            throw new IllegalStateException("补偿任务载荷解析失败", ex);
        }
        switch (task.getTaskType()) {
            case CompensationEnqueuer.ARCHIVE_UPLOAD -> archiveService.recoverPendingArchive(
                    payload.path("archiveId").asLong(), payload.path("actorId").asLong());
            case CompensationEnqueuer.REFUND_DISCHARGE -> {
                boolean done = dischargeService.recoverRefund(
                        payload.path("dischargeId").asLong(),
                        payload.path("actorId").asLong(),
                        payload.path("reason").asText(""));
                if (!done) {
                    throw new IllegalStateException("出院退款恢复未收尾");
                }
            }
            case CompensationEnqueuer.REFUND_EXAM -> {
                boolean done = examCancelService.recoverStoppedRefund(
                        payload.path("examOrderId").asLong(), payload.path("reason").asText(""));
                if (!done) {
                    throw new IllegalStateException("检查退款恢复未收尾");
                }
            }
            case CompensationEnqueuer.NOTIFICATION -> {
                List<String> userIds = new ArrayList<>();
                payload.path("userIds").forEach(node -> userIds.add(node.asText()));
                Map<String, String> params = new LinkedHashMap<>();
                payload.path("params").fields().forEachRemaining(
                        entry -> params.put(entry.getKey(), entry.getValue().asText("")));
                notificationPort.sendBatch(userIds,
                        payload.path("template").asText(),
                        params,
                        payload.path("bizType").asText(),
                        payload.path("bizId").asText(),
                        payload.path("idempotencyKey").asText());
            }
            case CompensationEnqueuer.OUTPATIENT_CHECK_IN_SYNC -> outpatientRetry().retryCheckInSync(
                    payload.path("registrationId").asText(),
                    payload.path("doctorId").asText(),
                    payload.path("actorUserId").asText());
            case CompensationEnqueuer.OUTPATIENT_VISIT_COMPLETE_SYNC -> outpatientRetry().retryVisitCompleteSync(
                    payload.path("registrationId").asText(),
                    payload.path("doctorId").asText(),
                    payload.path("actorUserId").asText());
            case CompensationEnqueuer.OUTPATIENT_QUEUE_REFRESH_SYNC -> outpatientRetry().retryQueueRefreshSync(
                    payload.path("doctorId").asText(),
                    java.time.LocalDate.parse(payload.path("visitDate").asText()));
            case CompensationEnqueuer.OUTPATIENT_PATIENT_TODAY_SYNC -> outpatientRetry().retryPatientTodaySync(
                    payload.path("patientId").asText());
            default -> throw new IllegalStateException("未知补偿任务类型: " + task.getTaskType());
        }
    }

    private OutpatientSyncRetryPort outpatientRetry() {
        OutpatientSyncRetryPort retry = outpatientSyncRetry == null ? null : outpatientSyncRetry.getIfAvailable();
        if (retry == null) {
            throw new IllegalStateException("门诊同步补偿重试不可用：joint 门诊适配器未启用");
        }
        return retry;
    }

    private void recordFailure(CompensationTaskEntity task, RuntimeException cause) {
        int attempts = (task.getAttempts() == null ? 0 : task.getAttempts()) + 1;
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        if (attempts >= MAX_ATTEMPTS) {
            finish(task, "FAILED", message, attempts);
            // 死信告警：error 级日志供日志告警规则抓取，含定位键不含病历/令牌。
            log.error("补偿任务死信告警 type={} dedupeKey={} attempts={} lastError={}",
                    task.getTaskType(), task.getDedupeKey(), attempts, message);
            return;
        }
        int version = task.getVersion() == null ? 0 : task.getVersion();
        taskMapper.update(null, new LambdaUpdateWrapper<CompensationTaskEntity>()
                .eq(CompensationTaskEntity::getId, task.getId())
                .eq(CompensationTaskEntity::getStatus, "RUNNING")
                .eq(CompensationTaskEntity::getVersion, version)
                .set(CompensationTaskEntity::getStatus, "PENDING")
                .set(CompensationTaskEntity::getAttempts, attempts)
                .set(CompensationTaskEntity::getLastError, message)
                .set(CompensationTaskEntity::getNextRetryAt, now().plusMinutes(backoffMinutes(attempts)))
                .set(CompensationTaskEntity::getVersion, version + 1)
                .set(CompensationTaskEntity::getUpdatedAt, now()));
        log.warn("补偿任务失败待重试 type={} dedupeKey={} attempts={} nextBackoffMinutes={}: {}",
                task.getTaskType(), task.getDedupeKey(), attempts, backoffMinutes(attempts), message);
    }

    private void finish(CompensationTaskEntity task, String status, String error) {
        finish(task, status, error, (task.getAttempts() == null ? 0 : task.getAttempts()) + 1);
    }

    private void finish(CompensationTaskEntity task, String status, String error, int attempts) {
        int version = task.getVersion() == null ? 0 : task.getVersion();
        taskMapper.update(null, new LambdaUpdateWrapper<CompensationTaskEntity>()
                .eq(CompensationTaskEntity::getId, task.getId())
                .eq(CompensationTaskEntity::getStatus, "RUNNING")
                .eq(CompensationTaskEntity::getVersion, version)
                .set(CompensationTaskEntity::getStatus, status)
                .set(CompensationTaskEntity::getAttempts, attempts)
                .set(CompensationTaskEntity::getLastError, error)
                .set(CompensationTaskEntity::getVersion, version + 1)
                .set(CompensationTaskEntity::getUpdatedAt, now()));
    }

    /** RUNNING 超时回收：执行实例崩溃后任务不永久卡死。 */
    private void reclaimStaleRunning() {
        taskMapper.update(null, new LambdaUpdateWrapper<CompensationTaskEntity>()
                .eq(CompensationTaskEntity::getStatus, "RUNNING")
                .le(CompensationTaskEntity::getUpdatedAt, now().minus(RUNNING_STALE_AFTER))
                .set(CompensationTaskEntity::getStatus, "PENDING")
                .set(CompensationTaskEntity::getNextRetryAt, now())
                .set(CompensationTaskEntity::getUpdatedAt, now()));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
