package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.emr.EmrModels.SectionInput;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.TreatmentPlanSyncTaskEntity;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.TreatmentPlanSyncTaskMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 检查/处方开立后，把处置汇总进门诊病历草稿的“处理计划”章节，
 * 医生在签名归档前确认完整病历。已签名病历不回写，避免破坏签名不可变性。
 *
 * <p>部分失败补偿（V17 outbox）：开立事务内先 {@link #enqueue} 落待同步任务，
 * 事务提交后 {@link #attempt} 立即尝试；同步失败只记任务重试状态、不回滚已开立的
 * 检查/处方，也不让开立请求报错导致同键重试重复开单。补偿扫描
 * {@link #retryPending} 按退避时间重试，dedupeKey + 处理计划行内去重保证不重复同步。</p>
 */
@Service
public class TreatmentPlanSyncService {

    private static final Logger log = LoggerFactory.getLogger(TreatmentPlanSyncService.class);
    static final int MAX_ATTEMPTS = 10;

    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final ObjectMapper objectMapper;
    private final TreatmentPlanSyncTaskMapper taskMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Autowired
    public TreatmentPlanSyncService(
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            ObjectMapper objectMapper,
            TreatmentPlanSyncTaskMapper taskMapper,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.objectMapper = objectMapper;
        this.taskMapper = taskMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * 开立事务内落待同步任务（与检查/处方同事务提交/回滚）。
     * dedupeKey 已存在时不重复落单（同单重试/重放）。
     */
    public void enqueue(String dedupeKey, long registrationId, String line, long actorId) {
        if (line == null || line.isBlank()) {
            return;
        }
        TreatmentPlanSyncTaskEntity task = new TreatmentPlanSyncTaskEntity();
        task.setVersion(0);
        task.setDedupeKey(dedupeKey);
        task.setRegistrationId(registrationId);
        task.setSyncLine(line.length() > 1000 ? line.substring(0, 1000) : line);
        task.setActorId(actorId);
        task.setStatus("PENDING");
        task.setAttempts(0);
        task.setNextRetryAt(now());
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException ex) {
            // 同业务单已落同步任务，不重复同步。
            log.debug("处理计划同步任务已存在 dedupeKey={}", dedupeKey);
        }
    }

    /**
     * 尝试同步一条任务：成功标 DONE，失败记 attempts/退避并保留 PENDING（超限标 FAILED）。
     * 永不向调用方抛错——开立已成功，同步失败走补偿重试。
     *
     * @return 是否已同步完成
     */
    public boolean attempt(String dedupeKey) {
        TreatmentPlanSyncTaskEntity task = findByDedupeKey(dedupeKey);
        if (task == null || "DONE".equals(task.getStatus())) {
            return task != null;
        }
        try {
            transactionTemplate.executeWithoutResult(status -> {
                doAppendToDraft(task.getRegistrationId(), task.getSyncLine(), task.getActorId());
                TreatmentPlanSyncTaskEntity fresh = taskMapper.selectById(task.getId());
                if (fresh != null && !"DONE".equals(fresh.getStatus())) {
                    fresh.setStatus("DONE");
                    fresh.setAttempts((fresh.getAttempts() == null ? 0 : fresh.getAttempts()) + 1);
                    fresh.setLastError(null);
                    taskMapper.updateById(fresh);
                }
            });
            return true;
        } catch (RuntimeException ex) {
            recordFailure(task.getId(), ex);
            return false;
        }
    }

    /** 补偿扫描：重试到期 PENDING 任务，返回本次同步成功条数。 */
    public int retryPending(int limit) {
        List<TreatmentPlanSyncTaskEntity> due = taskMapper.selectList(
                new LambdaQueryWrapper<TreatmentPlanSyncTaskEntity>()
                        .eq(TreatmentPlanSyncTaskEntity::getStatus, "PENDING")
                        .le(TreatmentPlanSyncTaskEntity::getNextRetryAt, now())
                        .orderByAsc(TreatmentPlanSyncTaskEntity::getNextRetryAt)
                        .last("LIMIT " + Math.max(1, Math.min(limit, 500))));
        int done = 0;
        for (TreatmentPlanSyncTaskEntity task : due) {
            if (attempt(task.getDedupeKey())) {
                done++;
            }
        }
        return done;
    }

    private void recordFailure(Long taskId, RuntimeException cause) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                TreatmentPlanSyncTaskEntity fresh = taskMapper.selectById(taskId);
                if (fresh == null || "DONE".equals(fresh.getStatus())) {
                    return;
                }
                int attempts = (fresh.getAttempts() == null ? 0 : fresh.getAttempts()) + 1;
                fresh.setAttempts(attempts);
                String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                fresh.setLastError(message.length() > 500 ? message.substring(0, 500) : message);
                if (attempts >= MAX_ATTEMPTS) {
                    fresh.setStatus("FAILED");
                    // 死信告警：error 级日志供日志告警规则抓取。
                    log.error("处理计划同步死信告警 dedupeKey={} attempts={} lastError={}",
                            fresh.getDedupeKey(), attempts, fresh.getLastError());
                } else {
                    // 指数退避：1,2,4,8,... 分钟，上限 240 分钟。
                    long backoffMinutes = Math.min(240L, 1L << Math.min(attempts - 1, 10));
                    fresh.setNextRetryAt(now().plusMinutes(backoffMinutes));
                }
                taskMapper.updateById(fresh);
            });
        } catch (RuntimeException ex) {
            log.warn("处理计划同步失败状态回写失败 taskId={}: {}", taskId, ex.getMessage());
        }
        log.warn("处理计划同步失败待重试 taskId={}: {}", taskId, cause.getMessage());
    }

    private TreatmentPlanSyncTaskEntity findByDedupeKey(String dedupeKey) {
        return taskMapper.selectOne(new LambdaQueryWrapper<TreatmentPlanSyncTaskEntity>()
                .eq(TreatmentPlanSyncTaskEntity::getDedupeKey, dedupeKey)
                .last("LIMIT 1"));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    @Transactional
    public void appendToDraft(long registrationId, String line, long actorId) {
        doAppendToDraft(registrationId, line, actorId);
    }

    private void doAppendToDraft(long registrationId, String line, long actorId) {
        if (line == null || line.isBlank()) {
            return;
        }
        // 锁病历行串行化版本生成，避免并发同步撞 uk_record_version 或互相覆盖。
        EmrRecordEntity record = emrRecordRepository.selectOne(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRegistrationId, registrationId)
                .eq(EmrRecordEntity::getEmrCategory, EmrRules.OUTPATIENT)
                .eq(EmrRecordEntity::getStatus, EmrRules.DRAFT)
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT 1 FOR UPDATE"));
        if (record == null || record.getCurrentVersionId() == null) {
            return;
        }
        EmrRecordVersionEntity current = versionMapper.selectById(record.getCurrentVersionId());
        if (current == null) {
            return;
        }
        List<SectionInput> next = new ArrayList<>();
        boolean found = false;
        boolean alreadySynced = false;
        for (EmrDocuments.Section section : EmrDocuments.read(objectMapper, current.getContentJson())) {
            String content = section.content() == null ? "" : section.content();
            if ("treatmentPlan".equals(section.code())) {
                found = true;
                if (content.contains(line)) {
                    alreadySynced = true;
                } else {
                    content = content.isBlank() ? line : content + "\n" + line;
                }
            }
            next.add(new SectionInput(section.code(), section.title(), content, section.fields()));
        }
        if (alreadySynced) {
            // 重试/重放时行已在处理计划中，不再生成新版本。
            return;
        }
        if (!found) {
            next.add(new SectionInput("treatmentPlan", "处理计划", line, null));
        }
        EmrDocuments.Stored stored = EmrDocuments.store(objectMapper, next, current.getContentJson());
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(current.getVersionNo() + 1);
        version.setContentJson(stored.json());
        version.setPlainText(stored.plain());
        version.setContentHash(stored.hash());
        version.setSource(EmrRules.MANUAL_EDIT);
        version.setChangeReason("检查/处方处置同步至处理计划，待医生签名确认");
        version.setBasedOnVersionId(current.getId());
        version.setVersionStatus(EmrRules.DRAFT);
        version.setDiffSegmentsJson(stored.diffJson());
        version.setCreatedBy(actorId);
        versionMapper.insert(version);
        record.setCurrentVersionId(version.getId());
        record.setUpdatedBy(actorId);
        emrRecordRepository.updateById(record);
    }
}
