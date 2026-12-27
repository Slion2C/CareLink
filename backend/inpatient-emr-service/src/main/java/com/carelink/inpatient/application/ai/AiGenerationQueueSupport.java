package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AiModels.GenerationTask;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.consultation.ConsultationRules;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrAiGenerationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrAiGenerationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * AI 生成任务队列持久化：排队落单、失败回写、行锁与重启恢复扫描（CAS 接管后
 * 按落库入参重建 Job 重新派发）。从 AiGenerationService 抽出，生成编排只负责
 * 受理校验、上下文收集与草稿落库。
 * <p>
 * 所有权令牌（V18）：派发与恢复接管都先 CAS claim 写入 owner_token + lease_expires_at，
 * 双实例同扫/同派只有一个 claim 成功；执行中写回（成功/失败）校验令牌一致，
 * 已被接管（令牌变更）的旧执行放弃写回，不覆盖新所有者结果。租约时长与恢复扫描的
 * RUNNING 超时同量级（默认 15 分钟），markRunning 时续租。
 */
final class AiGenerationQueueSupport {

    /** 所有权租约时长：与补偿扫描 RUNNING 超时默认值（15 分钟）一致，执行开始时续租。 */
    static final java.time.Duration OWNER_LEASE = java.time.Duration.ofMinutes(15);

    private final EmrAiGenerationMapper generationMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final ConsultationRecordMapper consultationMapper;
    private final AiWrites writes;

    AiGenerationQueueSupport(EmrAiGenerationMapper generationMapper,
            InpatientEncounterRepository encounterRepository,
            ConsultationRecordMapper consultationMapper, AiWrites writes) {
        this.generationMapper = generationMapper;
        this.encounterRepository = encounterRepository;
        this.consultationMapper = consultationMapper;
        this.writes = writes;
    }

    /**
     * AI 生成队列重启恢复扫描：QUEUED 超过排队超时（进程重启后无人派发）或
     * RUNNING 超过运行超时（执行线程随进程消失）的任务，按落库入参重建 Job 重新派发；
     * 存量任务缺 recordDate 等重排入参时标记 FAILED，不再无限卡在 QUEUED。
     * 接管用状态+版本+租约 CAS 并写入新所有权令牌，多实例同扫只有一个能派发；
     * 租约未过期的任务（仍有实例持有）不进候选集，也不被接管。
     *
     * @return 本次重新派发的任务数
     */
    int recoverStale(java.time.Duration queuedTimeout, java.time.Duration runningTimeout, int limit,
            java.util.function.Consumer<Job> dispatch) {
        LocalDateTime now = writes.now();
        List<EmrAiGenerationEntity> stale = generationMapper.selectList(
                new LambdaQueryWrapper<EmrAiGenerationEntity>()
                        .and(wrapper -> wrapper
                                .and(queued -> queued
                                        .eq(EmrAiGenerationEntity::getStatus, "QUEUED")
                                        .le(EmrAiGenerationEntity::getCreatedAt, now.minus(queuedTimeout)))
                                .or(running -> running
                                        .eq(EmrAiGenerationEntity::getStatus, "RUNNING")
                                        .le(EmrAiGenerationEntity::getStartedAt, now.minus(runningTimeout))))
                        .and(lease -> lease
                                .isNull(EmrAiGenerationEntity::getOwnerToken)
                                .or().isNull(EmrAiGenerationEntity::getLeaseExpiresAt)
                                .or().le(EmrAiGenerationEntity::getLeaseExpiresAt, now))
                        .orderByAsc(EmrAiGenerationEntity::getCreatedAt)
                        .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
        int redispatched = 0;
        for (EmrAiGenerationEntity row : stale) {
            if (row.getRecordDate() == null || row.getTemplateId() == null || row.getRequestedBy() == null) {
                markRecoveryFailed(row, null, "生成任务缺少恢复所需入参（病历日期/模板/发起医生），请重新发起生成");
                continue;
            }
            String ownerToken = claimForRecovery(row, now);
            if (ownerToken == null) {
                continue;
            }
            Job job = rebuildJob(row, ownerToken);
            if (job == null) {
                markRecoveryFailed(row, ownerToken, "生成任务关联的住院/问诊记录不存在，请重新发起生成");
                continue;
            }
            dispatch.accept(job);
            redispatched++;
        }
        return redispatched;
    }

    /**
     * 恢复接管 claim：状态+版本+租约已过期（或无主）三重 CAS，成功写入新令牌与租约。
     * 双实例同扫同一行只有一个返回令牌，另一个返回 null 直接跳过。
     */
    private String claimForRecovery(EmrAiGenerationEntity row, LocalDateTime now) {
        String ownerToken = java.util.UUID.randomUUID().toString();
        int rows = generationMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<EmrAiGenerationEntity>()
                        .eq(EmrAiGenerationEntity::getId, row.getId())
                        .eq(EmrAiGenerationEntity::getStatus, row.getStatus())
                        .eq(EmrAiGenerationEntity::getVersion, row.getVersion())
                        .and(lease -> lease
                                .isNull(EmrAiGenerationEntity::getOwnerToken)
                                .or().isNull(EmrAiGenerationEntity::getLeaseExpiresAt)
                                .or().le(EmrAiGenerationEntity::getLeaseExpiresAt, now))
                        .set(EmrAiGenerationEntity::getStatus, "QUEUED")
                        .set(EmrAiGenerationEntity::getProgressStage, "CONTEXT")
                        .set(EmrAiGenerationEntity::getProgressPercent, 10)
                        .set(EmrAiGenerationEntity::getOwnerToken, ownerToken)
                        .set(EmrAiGenerationEntity::getLeaseExpiresAt, now.plus(OWNER_LEASE))
                        .setSql("started_at = NULL")
                        .set(EmrAiGenerationEntity::getVersion,
                                (row.getVersion() == null ? 0 : row.getVersion()) + 1));
        return rows == 1 ? ownerToken : null;
    }

    /**
     * 正常派发 claim（Job 尚无令牌时）：仅无主或租约已过期的 QUEUED/RUNNING 任务可被认领，
     * 与恢复扫描同口径防双跑；认领失败返回 null，调用方放弃执行（已有所有者）。
     */
    String claimForDispatch(long generationId) {
        LocalDateTime now = writes.now();
        String ownerToken = java.util.UUID.randomUUID().toString();
        int rows = generationMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<EmrAiGenerationEntity>()
                        .eq(EmrAiGenerationEntity::getId, generationId)
                        .in(EmrAiGenerationEntity::getStatus, "QUEUED", "RUNNING")
                        .and(lease -> lease
                                .isNull(EmrAiGenerationEntity::getOwnerToken)
                                .or().isNull(EmrAiGenerationEntity::getLeaseExpiresAt)
                                .or().le(EmrAiGenerationEntity::getLeaseExpiresAt, now))
                        .set(EmrAiGenerationEntity::getOwnerToken, ownerToken)
                        .set(EmrAiGenerationEntity::getLeaseExpiresAt, now.plus(OWNER_LEASE)));
        return rows == 1 ? ownerToken : null;
    }

    /** 写回所有权校验：行上令牌与执行令牌一致才可写回；无令牌旧行仅接受无令牌执行。 */
    static boolean owns(EmrAiGenerationEntity row, String ownerToken) {
        return java.util.Objects.equals(row.getOwnerToken(), ownerToken);
    }

    private void markRecoveryFailed(EmrAiGenerationEntity row, String ownerToken, String message) {
        // 带令牌时只终结自己 claim 的行，避免误杀已被其他实例接管的任务；
        // 无令牌（缺入参直判失败）时只处理仍无主/租约过期的行。
        LocalDateTime now = writes.now();
        var update = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<EmrAiGenerationEntity>()
                .eq(EmrAiGenerationEntity::getId, row.getId())
                .in(EmrAiGenerationEntity::getStatus, "QUEUED", "RUNNING");
        if (ownerToken != null) {
            update.eq(EmrAiGenerationEntity::getOwnerToken, ownerToken);
        } else {
            update.and(lease -> lease
                    .isNull(EmrAiGenerationEntity::getOwnerToken)
                    .or().isNull(EmrAiGenerationEntity::getLeaseExpiresAt)
                    .or().le(EmrAiGenerationEntity::getLeaseExpiresAt, now));
        }
        generationMapper.update(null, update
                .set(EmrAiGenerationEntity::getStatus, "FAILED")
                .set(EmrAiGenerationEntity::getErrorCode, "RECOVERY_FAILED")
                .set(EmrAiGenerationEntity::getErrorMessage, message)
                .setSql("owner_token = NULL")
                .setSql("lease_expires_at = NULL")
                .set(EmrAiGenerationEntity::getFinishedAt, now));
    }

    private Job rebuildJob(EmrAiGenerationEntity row, String ownerToken) {
        List<String> sources = parseSourceIds(row.getAdditionalSourceIds());
        ActorSnapshot actor = new ActorSnapshot(
                row.getCreatedBy() == null ? Long.toString(row.getRequestedBy()) : Long.toString(row.getCreatedBy()),
                Set.of(), Set.of(), null, row.getRequestedBy(), "recovery-" + row.getId());
        if (row.getConsultationId() != null) {
            ConsultationRecordEntity consultation =
                    consultationMapper.selectById(row.getConsultationId());
            if (consultation == null) {
                return null;
            }
            return new Job(row.getId(), consultation.getEncounterId(), row.getTemplateId(), row.getRecordType(),
                    row.getRecordDate(), row.getInstruction(), row.getExistingRecordId(), sources, actor,
                    consultation.getId(), consultation.getRegistrationId(), consultation.getEmrCategory(),
                    consultation.getPatientId(), consultation.getDepartmentId(), ownerToken);
        }
        InpatientEncounterEntity encounter = row.getEncounterId() == null
                ? null : encounterRepository.selectById(row.getEncounterId());
        if (encounter == null) {
            return null;
        }
        return new Job(row.getId(), encounter.getId(), row.getTemplateId(), row.getRecordType(),
                row.getRecordDate(), row.getInstruction(), row.getExistingRecordId(), sources, actor,
                null, null, ConsultationRules.INPATIENT, encounter.getPatientId(),
                encounter.getAdmittingDepartmentId(), ownerToken);
    }

    private List<String> parseSourceIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> values = new ArrayList<>();
            for (JsonNode node : writes.objectMapper.readTree(json)) {
                if (node.isTextual() && !node.asText().isBlank()) {
                    values.add(node.asText());
                }
            }
            return List.copyOf(values);
        } catch (Exception ex) {
            return List.of();
        }
    }

    GenerationTask insertQueued( ActorSnapshot actor, InpatientEncounterEntity encounter, EmrTemplateEntity template, String recordType, LocalDate recordDate, String instruction, String idempotencyKey, Long existingRecordId, List<String> additionalSourceIds ) {
        EmrAiGenerationEntity row = new EmrAiGenerationEntity();
        row.setVersion(0);
        row.setGenerationNo("G" + IdWorker.getIdStr());
        row.setEncounterId(encounter.getId());
        row.setEmrCategory(ConsultationRules.INPATIENT);
        row.setTemplateId(template.getId());
        row.setRecordType(recordType);
        row.setInstruction(AiGenerationSectionBuilder.clip(instruction, 4000));
        row.setRequestedBy(actor.doctorId());
        row.setPromptVersion("1");
        row.setModelName(null); // 排队中模型未定，完成后以响应 modelVersion 回填，不预标模拟
        row.setStatus("QUEUED");
        row.setProgressStage("CONTEXT");
        row.setProgressPercent(10);
        row.setIdempotencyKey(idempotencyKey);
        row.setRecordDate(recordDate);
        row.setExistingRecordId(existingRecordId);
        row.setAdditionalSourceIds(AiGenerationSectionBuilder.clip(writes.json(additionalSourceIds), 2000));
        row.setCreatedBy(ClinicalIds.parseId(actor.userId(), "操作者编号"));
        row.setUpdatedBy(row.getCreatedBy());
        AiWrites.insert(() -> generationMapper.insert(row), "生成任务已存在");
        return AiGenerationSectionBuilder.toTask(row);
    }

    void markFailed(long generationId, String ownerToken, RuntimeException ex) {
        try {
            writes.write(() -> {
                writes.refresh();
                EmrAiGenerationEntity row = lockGeneration(generationId);
                if ("SUCCEEDED".equals(row.getStatus()) || "CANCELLED".equals(row.getStatus())) { return Boolean.TRUE; }
                // 已被其他实例接管（令牌变更）时放弃写回，不覆盖新所有者的执行结果。
                if (!owns(row, ownerToken)) { return Boolean.TRUE; }
                row.setStatus("FAILED");
                row.setErrorCode(ex instanceof InpatientException inpatient ? Integer.toString(inpatient.getErrorCode().getCode()) : "GENERATION_FAILED");
                row.setErrorMessage(AiGenerationSectionBuilder.clip(ex.getMessage(), 500));
                row.setFinishedAt(writes.now());
                row.setUpdatedBy(AiGenerationSectionBuilder.userId(row));
                PersistenceFailures.update(() -> generationMapper.updateById(row), "生成任务冲突");
                clearOwner(row.getId());
                return Boolean.TRUE;
            });
        } catch (RuntimeException ignored) {
            // 失败回写不能覆盖已成功的任务，也不再向外抛。
        }
    }

    /** 终态清空所有权（MP 默认不更新 null 字段，须显式 setSql）。 */
    void clearOwner(long generationId) {
        clearOwner(generationMapper, generationId);
    }

    static void clearOwner(EmrAiGenerationMapper generationMapper, long generationId) {
        generationMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<EmrAiGenerationEntity>()
                        .eq(EmrAiGenerationEntity::getId, generationId)
                        .setSql("owner_token = NULL")
                        .setSql("lease_expires_at = NULL"));
    }

    EmrAiGenerationEntity lockGeneration(long id) {
        List<EmrAiGenerationEntity> rows = generationMapper.selectList(new LambdaQueryWrapper<EmrAiGenerationEntity>()
                .eq(EmrAiGenerationEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) { throw new DomainExceptions.ResourceNotFoundException("生成任务不存在"); }
        return rows.get(0);
    }

}
