package com.carelink.inpatient.application.compensation;

import com.carelink.inpatient.application.port.OutpatientSyncCompensationPort;
import com.carelink.inpatient.infrastructure.persistence.entity.CompensationTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CompensationTaskMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用补偿 outbox 入队（V19）：归档上传/退款/通知部分失败时落单，
 * 与业务事务同事务调用时随业务一起提交/回滚；事务外调用为独立落单。
 * dedupeKey 唯一：同业务重复失败只保留一份待重试任务（已 DONE/FAILED 的不复活，
 * 避免已完成业务被重复执行；死信需人工核查后处理）。
 * 入队失败只打日志不抛错——补偿落单不能盖住主流程结果。
 */
@Component
public class CompensationEnqueuer implements OutpatientSyncCompensationPort {

    private static final Logger log = LoggerFactory.getLogger(CompensationEnqueuer.class);

    public static final String ARCHIVE_UPLOAD = "ARCHIVE_UPLOAD";
    public static final String REFUND_DISCHARGE = "REFUND_DISCHARGE";
    public static final String REFUND_EXAM = "REFUND_EXAM";
    public static final String NOTIFICATION = "NOTIFICATION";
    public static final String OUTPATIENT_CHECK_IN_SYNC = "OUTPATIENT_CHECK_IN_SYNC";
    public static final String OUTPATIENT_VISIT_COMPLETE_SYNC = "OUTPATIENT_VISIT_COMPLETE_SYNC";
    public static final String OUTPATIENT_QUEUE_REFRESH_SYNC = "OUTPATIENT_QUEUE_REFRESH_SYNC";
    public static final String OUTPATIENT_PATIENT_TODAY_SYNC = "OUTPATIENT_PATIENT_TODAY_SYNC";

    private final CompensationTaskMapper taskMapper;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public CompensationEnqueuer(CompensationTaskMapper taskMapper, ObjectMapper objectMapper, Clock clock) {
        this.taskMapper = taskMapper;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public void enqueueArchiveUpload(long archiveId, long actorId) {
        enqueue(ARCHIVE_UPLOAD, "archive:" + archiveId,
                Map.of("archiveId", archiveId, "actorId", actorId));
    }

    public void enqueueRefundDischarge(long dischargeId, long actorId, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dischargeId", dischargeId);
        payload.put("actorId", actorId);
        payload.put("reason", reason == null ? "" : reason);
        enqueue(REFUND_DISCHARGE, "refund-discharge:" + dischargeId, payload);
    }

    public void enqueueRefundExam(long examOrderId) {
        enqueueRefundExam(examOrderId, null);
    }

    public void enqueueRefundExam(long examOrderId, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("examOrderId", examOrderId);
        payload.put("reason", reason == null ? "" : reason);
        enqueue(REFUND_EXAM, "refund-exam:" + examOrderId, payload);
    }

    /** 通知补偿：idempotencyKey 必须与首次发送同键，重试不重复通知。 */
    public void enqueueNotification(List<String> userIds, String template, Map<String, String> params,
                                    String bizType, String bizId, String idempotencyKey) {
        if (userIds == null || userIds.isEmpty() || template == null || idempotencyKey == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userIds", List.copyOf(userIds));
        payload.put("template", template);
        payload.put("params", params == null ? Map.of() : Map.copyOf(params));
        payload.put("bizType", bizType == null ? "" : bizType);
        payload.put("bizId", bizId == null ? "" : bizId);
        payload.put("idempotencyKey", idempotencyKey);
        enqueue(NOTIFICATION, "notify:" + idempotencyKey, payload);
    }

    @Override
    public void enqueueCheckInSync(String registrationId, String doctorId, String actorUserId) {
        enqueueOutpatientSync(OUTPATIENT_CHECK_IN_SYNC, "outpatient-check-in-sync:" + registrationId,
                registrationId, doctorId, actorUserId);
    }

    @Override
    public void enqueueVisitCompleteSync(String registrationId, String doctorId, String actorUserId) {
        enqueueOutpatientSync(OUTPATIENT_VISIT_COMPLETE_SYNC, "outpatient-visit-complete-sync:" + registrationId,
                registrationId, doctorId, actorUserId);
    }

    @Override
    public void enqueueQueueRefreshSync(String doctorId, java.time.LocalDate visitDate) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("doctorId", doctorId == null ? "" : doctorId);
        payload.put("visitDate", visitDate == null ? "" : visitDate.toString());
        enqueue(OUTPATIENT_QUEUE_REFRESH_SYNC,
                "outpatient-queue-refresh-sync:" + doctorId + ":" + visitDate, payload);
    }

    @Override
    public void enqueuePatientTodaySync(String patientId) {
        enqueue(OUTPATIENT_PATIENT_TODAY_SYNC, "outpatient-patient-today-sync:" + patientId,
                Map.of("patientId", patientId == null ? "" : patientId));
    }

    private void enqueueOutpatientSync(String taskType, String dedupeKey,
                                       String registrationId, String doctorId, String actorUserId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("registrationId", registrationId == null ? "" : registrationId);
        payload.put("doctorId", doctorId == null ? "" : doctorId);
        payload.put("actorUserId", actorUserId == null ? "" : actorUserId);
        enqueue(taskType, dedupeKey, payload);
    }

    public void enqueue(String taskType, String dedupeKey, Map<String, ?> payload) {
        CompensationTaskEntity task = new CompensationTaskEntity();
        try {
            task.setVersion(0);
            task.setTaskType(taskType);
            task.setDedupeKey(dedupeKey.length() > 191 ? dedupeKey.substring(0, 191) : dedupeKey);
            task.setPayloadJson(objectMapper.writeValueAsString(payload));
            task.setStatus("PENDING");
            task.setAttempts(0);
            task.setNextRetryAt(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
            taskMapper.insert(task);
        } catch (DuplicateKeyException ex) {
            // 同业务再次失败且旧任务已 DONE（如撤销后重新发起再撤销）：复活重跑；
            // FAILED 死信不自动复活，避免扫描补落单把死信无限重试，须管理员经
            // 死信复活入口（CompensationTaskService.reviveDeadLetter）人工处理。
            try {
                int revived = taskMapper.update(null,
                        new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<CompensationTaskEntity>()
                                .eq(CompensationTaskEntity::getDedupeKey, task.getDedupeKey())
                                .eq(CompensationTaskEntity::getStatus, "DONE")
                                .set(CompensationTaskEntity::getStatus, "PENDING")
                                .set(CompensationTaskEntity::getPayloadJson, task.getPayloadJson())
                                .set(CompensationTaskEntity::getAttempts, 0)
                                .set(CompensationTaskEntity::getLastError, null)
                                .set(CompensationTaskEntity::getNextRetryAt, task.getNextRetryAt())
                                .setSql("version = version + 1"));
                if (revived == 0) {
                    log.debug("补偿任务已存在 dedupeKey={}", dedupeKey);
                }
            } catch (RuntimeException reviveEx) {
                log.warn("补偿任务复活失败 dedupeKey={}: {}", dedupeKey, reviveEx.getMessage());
            }
        } catch (RuntimeException | JsonProcessingException ex) {
            log.warn("补偿任务落单失败 type={} dedupeKey={}: {}", taskType, dedupeKey, ex.getMessage());
        }
    }
}
