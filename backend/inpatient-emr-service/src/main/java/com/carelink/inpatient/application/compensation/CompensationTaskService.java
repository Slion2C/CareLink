package com.carelink.inpatient.application.compensation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.discharge.DischargeService;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.exam.ExamCancelService;
import com.carelink.inpatient.application.port.NotificationPort;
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
 * 费用所属出院、STOPPED 检查单）由 {@link #enqueueStaleRecoveries} 补落单，
 * 之后统一走 outbox 重试/退避/死信。</p>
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
        return enqueued;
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
            default -> throw new IllegalStateException("未知补偿任务类型: " + task.getTaskType());
        }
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
