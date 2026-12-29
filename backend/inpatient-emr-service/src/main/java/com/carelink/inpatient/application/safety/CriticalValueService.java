package com.carelink.inpatient.application.safety;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.safety.ClinicalSafetyModels.CriticalValueAckRequest;
import com.carelink.inpatient.application.safety.ClinicalSafetyModels.CriticalValueAlert;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CriticalValueAlertEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CriticalValueAlertMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 模块 L 危急值队列、医生签收回写病程草稿与超时升级。
 */
@Service
public class CriticalValueService {

    private static final String BIZ_TYPE_CRITICAL_VALUE_ALERT = "CRITICAL_VALUE_ALERT";
    private static final String EVENT_TYPE_ESCALATION = "CRITICAL_VALUE_ESCALATION";

    private static final Logger log = LoggerFactory.getLogger(CriticalValueService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> STATUSES = Set.of("UNACKED", "ACKED", "CLOSED");
    private static final Set<String> SOURCE_TYPES = Set.of("LIS", "PACS");
    private static final String UNACKED = "UNACKED";
    private static final String ACKED = "ACKED";
    private static final String DRAFT = "DRAFT";
    private static final String CRITICAL_VALUE = "CRITICAL_VALUE";

    private final CriticalValueAlertMapper alertMapper;
    private final WardRepository wardRepository;
    private final InpatientEncounterRepository encounterRepository;
    private final BedRepository bedRepository;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrTemplateMapper templateMapper;
    private final StaffPort staffPort;
    private final NotificationPort notificationPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private com.carelink.inpatient.application.compensation.CompensationEnqueuer compensationEnqueuer;

    private com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper taskMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTaskMapper(
            com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper taskMapper) {
        this.taskMapper = taskMapper;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCompensationEnqueuer(
            com.carelink.inpatient.application.compensation.CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }

    public CriticalValueService(
            CriticalValueAlertMapper alertMapper,
            WardRepository wardRepository,
            InpatientEncounterRepository encounterRepository,
            BedRepository bedRepository,
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            EmrTemplateMapper templateMapper,
            StaffPort staffPort,
            NotificationPort notificationPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.alertMapper = alertMapper;
        this.wardRepository = wardRepository;
        this.encounterRepository = encounterRepository;
        this.bedRepository = bedRepository;
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.templateMapper = templateMapper;
        this.staffPort = staffPort;
        this.notificationPort = notificationPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public List<CriticalValueAlert> list(String wardId, String status, String encounterId, String sourceType) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER);
        long wardKey = ClinicalIds.parseId(wardId, "病区编号");
        String state = optionalOneOf(status, STATUSES, "危急值状态");
        String source = optionalOneOf(sourceType, SOURCE_TYPES, "危急值来源");
        Long encounterFilter = optionalId(encounterId, "住院记录编号");
        flush();
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, wardKey);
        List<InpatientEncounterEntity> encounters = encounterRepository.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getWardId, wardKey));
        if (!WardAccessGuard.canReadLocalWard(actor, ward)) {
            // 病区未命中回落责任∪指派：只看本人责任/指派任务患者的危急值；
            // 护士 wardIds 未下发时病区级读本地 ACTIVE 病区，看全病区（canReadLocalWard 已放行；签收写仍限责任/病区）
            java.util.Set<Long> visible = new java.util.LinkedHashSet<>(
                    com.carelink.inpatient.application.emr.ClinicalAccess
                            .responsibleEncounterIds(actor, encounters, staffPort));
            Long selfNurse = com.carelink.inpatient.application.emr.ClinicalAccess
                    .resolveNurseId(actor, staffPort);
            if (selfNurse != null && taskMapper != null) {
                taskMapper.selectList(new LambdaQueryWrapper<
                                com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity>()
                                .eq(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getWardId, wardKey)
                                .eq(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getAssignedNurseId, selfNurse)
                                .select(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getEncounterId))
                        .forEach(task -> {
                            if (task.getEncounterId() != null) {
                                visible.add(task.getEncounterId());
                            }
                        });
            }
            if (visible.isEmpty()) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
            }
            encounters = encounters.stream()
                    .filter(e -> visible.contains(e.getId())).toList();
        }
        List<Long> encounterIds = encounters.stream().map(InpatientEncounterEntity::getId).toList();
        if (encounterIds.isEmpty()) {
            return List.of();
        }
        if (encounterFilter != null && !encounterIds.contains(encounterFilter)) {
            return List.of();
        }
        // 队列排序与紧急播报统一（见 queueComparator）：不用上报倒序，
        // 否则最早上报、已超时升级的告警会被新上报沉底。
        LambdaQueryWrapper<CriticalValueAlertEntity> query = new LambdaQueryWrapper<CriticalValueAlertEntity>()
                .in(CriticalValueAlertEntity::getEncounterId, encounterIds)
                .orderByAsc(CriticalValueAlertEntity::getId);
        if (state != null) {
            query.eq(CriticalValueAlertEntity::getStatus, state);
        }
        if (encounterFilter != null) {
            query.eq(CriticalValueAlertEntity::getEncounterId, encounterFilter);
        }
        if (source != null) {
            query.eq(CriticalValueAlertEntity::getSourceType, source);
        }
        Map<Long, InpatientEncounterEntity> encounterById = new LinkedHashMap<>();
        for (InpatientEncounterEntity encounter : encounters) {
            encounterById.put(encounter.getId(), encounter);
        }
        Map<Long, String> bedNoByEncounterId = currentBedNos(encounters);
        List<CriticalValueAlertEntity> rows = new ArrayList<>(alertMapper.selectList(query));
        rows.sort(queueComparator(utcNow()));
        return rows.stream()
                .map(row -> toView(row, currentBedNo(row, encounterById.get(row.getEncounterId()),
                        bedNoByEncounterId.get(row.getEncounterId()))))
                .toList();
    }

    /**
     * 危急值队列统一排序（队列页与前端紧急播报同一规则，后端为准）：
     * 已升级/超时未签收优先 → 其余未签收 → 已签收/已关闭；
     * 同级按签收截止升序（无截止沉底）→ 上报时间升序 → 编号升序。
     * 超时以服务端 UTC 时钟判定，不依赖数据库时区与升级任务是否已跑。
     */
    static Comparator<CriticalValueAlertEntity> queueComparator(LocalDateTime now) {
        return CriticalValueOrdering.queueComparator(now);
    }

    public CriticalValueAlert ack(String alertId, String idempotencyKey, CriticalValueAckRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        long alertKey = ClinicalIds.parseId(alertId, "危急值编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        String note = command.actionNote() == null ? "" : command.actionNote().trim();
        if (note.isEmpty()) {
            throw new DomainExceptions.ValidationException("处置措施不能为空");
        }
        if (note.length() > 1000) {
            throw new DomainExceptions.ValidationException("处置措施不能超过 1000 字");
        }
        if (command.version() == null || command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        CriticalValueAckRequest normalized = new CriticalValueAckRequest(note, command.version());
        return idempotencyGuard.execute(
                actor.userId(),
                "L-02:" + alertKey,
                idempotencyKey,
                canonical(normalized),
                () -> ackAfterGuard(actor, alertKey, normalized)
        );
    }

    private CriticalValueAlert ackAfterGuard(
            AuthenticatedActor actor,
            long alertId,
            CriticalValueAckRequest command
    ) {
        flush();
        CriticalValueAlertEntity alert = alertMapper.selectById(alertId);
        if (alert == null) {
            throw new DomainExceptions.ResourceNotFoundException("危急值不存在");
        }
        if (alert.getEncounterId() == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(alert.getEncounterId());
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        if (encounter.getWardId() == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, encounter.getWardId());
        com.carelink.inpatient.application.emr.ClinicalAccess.assertWardOrResponsible(
                actor, encounter, ward.getWardCode(), staffPort, "无权访问该病区");
        long doctorId = resolveDoctorId(actor);
        Long wardId = ward.getId();
        Long encounterId = encounter.getId();
        CriticalValueAlert result = transactionTemplate.execute(status -> ackLocked(
                actor,
                wardId,
                encounterId,
                alertId,
                doctorId,
                command.actionNote(),
                command.version()
        ));
        if (result == null) {
            throw new IllegalStateException("危急值签收事务没有返回结果");
        }
        return result;
    }

    private CriticalValueAlert ackLocked(
            AuthenticatedActor actor,
            long wardId,
            long encounterId,
            long alertId,
            long doctorId,
            String actionNote,
            long expectedVersion
    ) {
        flush();
        WardEntity ward = wardRepository.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getId, wardId)
                .last("FOR UPDATE"));
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounterId)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        CriticalValueAlertEntity alert = alertMapper.selectOne(new LambdaQueryWrapper<CriticalValueAlertEntity>()
                .eq(CriticalValueAlertEntity::getId, alertId)
                .last("FOR UPDATE"));
        if (alert == null) {
            throw new DomainExceptions.ResourceNotFoundException("危急值不存在");
        }
        if (!Objects.equals(alert.getEncounterId(), encounterId)) {
            throw new DomainExceptions.StateConflictException("危急值归属的住院记录已变化，请刷新后重试");
        }
        if (!Objects.equals(encounter.getWardId(), wardId)) {
            throw new DomainExceptions.StateConflictException("患者病区已变更，请刷新后重试");
        }
        com.carelink.inpatient.application.emr.ClinicalAccess.assertWardOrResponsible(
                actor, encounter, ward.getWardCode(), staffPort, "无权访问该病区");
        if (!UNACKED.equals(alert.getStatus())) {
            throw new DomainExceptions.StateConflictException("危急值已签收或已关闭，不能重复签收");
        }
        Integer currentVersion = alert.getVersion();
        if (currentVersion == null || currentVersion.longValue() != expectedVersion) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    PersistenceFailures.VERSION_CONFLICT_MESSAGE);
        }
        LocalDateTime now = utcNow();
        long actorId = actorId(actor, doctorId);
        long recordId = createDraftEmr(actorId, doctorId, encounter, alert, actionNote, now);
        alert.setStatus(ACKED);
        alert.setActionNote(actionNote);
        alert.setHandledBy(doctorId);
        alert.setHandledAt(now);
        alert.setLinkedEmrRecordId(recordId);
        int updated = alertMapper.updateById(alert);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    PersistenceFailures.VERSION_CONFLICT_MESSAGE);
        }
        flush();
        CriticalValueAlertEntity fresh = alertMapper.selectById(alertId);
        CriticalValueAlertEntity view = fresh == null ? alert : fresh;
        return toView(view, currentBedNo(view, encounter));
    }

    private long createDraftEmr(
            long actorId,
            long doctorId,
            InpatientEncounterEntity encounter,
            CriticalValueAlertEntity alert,
            String actionNote,
            LocalDateTime now
    ) {
        if (encounter.getPatientId() == null || encounter.getAdmittingDepartmentId() == null) {
            throw new DomainExceptions.StateConflictException("住院记录缺少患者或科室，无法回写病程记录");
        }
        List<EmrTemplateEntity> templates = templateMapper.selectList(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getRecordType, "DAILY_COURSE")
                .eq(EmrTemplateEntity::getStatus, "ACTIVE")
                .orderByAsc(EmrTemplateEntity::getId)
                .last("LIMIT 1"));
        Long templateId = templates.isEmpty() ? 0L : templates.get(0).getId();
        String templateVersion = templates.isEmpty() || templates.get(0).getTemplateVersion() == null
                || templates.get(0).getTemplateVersion().isBlank()
                ? CRITICAL_VALUE
                : templates.get(0).getTemplateVersion();
        LocalDate recordDate = LocalDate.ofInstant(clock.instant(), SHANGHAI);
        List<EmrRecordEntity> latest = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getEncounterId, encounter.getId())
                .eq(EmrRecordEntity::getRecordType, "DAILY_COURSE")
                .eq(EmrRecordEntity::getRecordDate, recordDate)
                .orderByDesc(EmrRecordEntity::getRecordSeq)
                .last("LIMIT 1"));
        int recordSeq = latest.isEmpty() || latest.get(0).getRecordSeq() == null
                ? 1
                : latest.get(0).getRecordSeq() + 1;
        String plainText = dispositionText(alert, currentBedNo(alert, encounter), actionNote, now);
        String contentJson = contentJson(alert, plainText, now);
        EmrRecordEntity record = new EmrRecordEntity();
        record.setVersion(0);
        record.setRecordNo("EMR" + IdWorker.getIdStr());
        record.setEncounterId(encounter.getId());
        record.setEmrCategory("INPATIENT");
        record.setPatientId(encounter.getPatientId());
        record.setRecordType("DAILY_COURSE");
        record.setTitle("危急值处置病程记录");
        record.setRecordDate(recordDate);
        record.setRecordSeq(recordSeq);
        record.setTemplateId(templateId);
        record.setTemplateVersion(templateVersion);
        record.setAuthorDoctorId(doctorId);
        record.setDepartmentId(encounter.getAdmittingDepartmentId());
        record.setStatus(DRAFT);
        record.setCreationSource(CRITICAL_VALUE);
        record.setReviewStage("RESIDENT_DRAFT");
        record.setDueRule("24小时内完成");
        record.setDueAt(now.plusHours(24));
        record.setQcStatus("ON_TIME");
        record.setCreatedBy(actorId);
        record.setUpdatedBy(actorId);
        PersistenceFailures.call(() -> {
            int rows = emrRecordRepository.insert(record);
            return rows == 1 ? Boolean.TRUE : null;
        }, "危急值回写病程记录冲突");
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(1);
        version.setContentJson(contentJson);
        version.setPlainText(plainText);
        version.setContentHash(sha256(contentJson));
        version.setSource(CRITICAL_VALUE);
        version.setChangeReason("危急值签收自动生成处置病程草稿");
        version.setVersionStatus(DRAFT);
        version.setCreatedBy(actorId);
        PersistenceFailures.call(() -> {
            int rows = versionMapper.insert(version);
            return rows == 1 ? Boolean.TRUE : null;
        }, "病历版本号冲突");
        record.setCurrentVersionId(version.getId());
        PersistenceFailures.update(() -> emrRecordRepository.updateById(record), "危急值回写病程记录冲突");
        return record.getId();
    }

    private String dispositionText(
            CriticalValueAlertEntity alert, String bedNo, String actionNote, LocalDateTime now) {
        StringBuilder text = new StringBuilder();
        text.append("危急值处置记录\n")
                .append("危急值报告号：").append(nullToEmpty(alert.getAlertNo())).append('\n')
                .append("危急项名称：").append(nullToEmpty(alert.getItemName())).append('\n')
                .append("危急值结果：").append(nullToEmpty(alert.getValueText())).append('\n');
        if (alert.getRefRange() != null && !alert.getRefRange().isBlank()) {
            text.append("参考范围：").append(alert.getRefRange()).append('\n');
        }
        if (bedNo != null && !bedNo.isBlank()) {
            text.append("床位号：").append(bedNo).append('\n');
        }
        text.append("报告时间（UTC）：").append(alert.getReportedAt()).append('\n')
                .append("签收处置时间（UTC）：").append(now).append('\n')
                .append("处置措施：").append(nullToEmpty(actionNote));
        return text.toString();
    }

    private String contentJson(CriticalValueAlertEntity alert, String plainText, LocalDateTime now) {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode sections = root.putArray("sections");
        ObjectNode section = sections.addObject();
        section.put("code", "criticalValueDisposition");
        section.put("title", "危急值处置记录");
        section.put("content", plainText);
        ObjectNode fields = section.putObject("fields");
        fields.put("alertNo", nullToEmpty(alert.getAlertNo()));
        fields.put("itemName", nullToEmpty(alert.getItemName()));
        fields.put("valueText", nullToEmpty(alert.getValueText()));
        fields.put("handledAt", now.toString());
        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("危急值病程内容序列化失败", ex);
        }
    }

    /**
     * 超时未签收升级：status=UNACKED、escalated=0、deadline_at < now(UTC)。
     * wardId 为空时不限病区；返回本次升级的告警数量。通知失败不回滚升级状态。
     */
    public int escalateOverdue(String wardId) {
        Long wardFilter = wardId == null || wardId.isBlank() ? null : ClinicalIds.parseId(wardId, "病区编号");
        LocalDateTime now = utcNow();
        flush();
        LambdaQueryWrapper<CriticalValueAlertEntity> query = new LambdaQueryWrapper<CriticalValueAlertEntity>()
                .eq(CriticalValueAlertEntity::getStatus, UNACKED)
                .eq(CriticalValueAlertEntity::getEscalated, 0)
                .lt(CriticalValueAlertEntity::getDeadlineAt, now)
                .orderByAsc(CriticalValueAlertEntity::getId);
        if (wardFilter != null) {
            WardAccessGuard.requireWard(wardRepository, wardFilter);
            List<Long> encounterIds = encounterRepository.selectList(
                    new LambdaQueryWrapper<InpatientEncounterEntity>()
                            .eq(InpatientEncounterEntity::getWardId, wardFilter))
                    .stream().map(InpatientEncounterEntity::getId).toList();
            if (encounterIds.isEmpty()) {
                return 0;
            }
            query.in(CriticalValueAlertEntity::getEncounterId, encounterIds);
        }
        List<Long> overdueIds = alertMapper.selectList(query).stream().map(CriticalValueAlertEntity::getId).toList();
        if (overdueIds.isEmpty()) {
            return 0;
        }
        List<EscalatedAlert> escalated = transactionTemplate.execute(status -> markEscalated(overdueIds, now));
        if (escalated == null || escalated.isEmpty()) {
            return 0;
        }
        for (EscalatedAlert target : escalated) {
            try {
                InpatientEncounterEntity encounter = encounterRepository.selectById(target.encounterId());
                List<String> userIds = notifyUserIds(encounter);
                if (userIds.isEmpty()) {
                    continue;
                }
                String alertIdText = String.valueOf(target.alertId());
                Map<String, String> params = new LinkedHashMap<>();
                params.put("alertNo", nullToEmpty(target.alertNo()));
                // 升级通知同样取当前床位，避免转床后按存量快照找错床。
                String bedCode = encounter == null || encounter.getBedId() == null
                        ? target.bedCode()
                        : currentBedNo(null, encounter);
                params.put("bedCode", nullToEmpty(bedCode == null ? target.bedCode() : bedCode));
                params.put("itemName", nullToEmpty(target.itemName()));
                params.put("eventType", EVENT_TYPE_ESCALATION);
                String notifyKey = IdempotencyKeys.fit("critical-value-escalate:" + alertIdText + ":"
                        + java.util.UUID.randomUUID().toString().replace("-", ""));
                try {
                    notificationPort.sendBatch(
                            userIds,
                            NotificationPort.TEMPLATE_NURSING_TASK,
                            params,
                            BIZ_TYPE_CRITICAL_VALUE_ALERT,
                            alertIdText,
                            notifyKey
                    );
                } catch (RuntimeException notifyEx) {
                    // 危急值通知失败落补偿单同键重试，升级状态已保留。
                    if (compensationEnqueuer != null) {
                        compensationEnqueuer.enqueueNotification(userIds,
                                NotificationPort.TEMPLATE_NURSING_TASK, params,
                                BIZ_TYPE_CRITICAL_VALUE_ALERT, alertIdText, notifyKey);
                    }
                    throw notifyEx;
                }
            } catch (RuntimeException ex) {
                log.warn("危急值升级通知失败，升级状态已保留: alertId={}, alertNo={}, {}",
                        target.alertId(), target.alertNo(), ex.getMessage());
            }
        }
        return escalated.size();
    }

    private List<EscalatedAlert> markEscalated(List<Long> overdueIds, LocalDateTime now) {
        flush();
        List<EscalatedAlert> rows = new ArrayList<>();
        for (Long id : overdueIds) {
            CriticalValueAlertEntity alert = alertMapper.selectOne(new LambdaQueryWrapper<CriticalValueAlertEntity>()
                    .eq(CriticalValueAlertEntity::getId, id)
                    .last("FOR UPDATE"));
            if (alert == null
                    || !UNACKED.equals(alert.getStatus())
                    || alert.getEscalated() == null
                    || alert.getEscalated() != 0
                    || alert.getDeadlineAt() == null
                    || !alert.getDeadlineAt().isBefore(now)) {
                continue;
            }
            alert.setEscalated(1);
            int updated = alertMapper.updateById(alert);
            if (updated == 1) {
                rows.add(new EscalatedAlert(
                        alert.getId(),
                        alert.getAlertNo(),
                        alert.getEncounterId(),
                        alert.getBedNo(),
                        alert.getItemName()
                ));
            }
        }
        return rows;
    }

    private List<String> notifyUserIds(InpatientEncounterEntity encounter) {
        if (encounter == null) {
            return List.of();
        }
        Set<String> userIds = new LinkedHashSet<>();
        String departmentId = encounter.getAdmittingDepartmentId() == null
                ? null
                : Long.toString(encounter.getAdmittingDepartmentId());
        addDoctorUserId(userIds, encounter.getResidentDoctorId(), departmentId);
        addDoctorUserId(userIds, encounter.getAttendingDoctorId(), departmentId);
        return List.copyOf(userIds);
    }

    private void addDoctorUserId(Set<String> target, Long doctorId, String departmentId) {
        if (doctorId == null) {
            return;
        }
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(doctorId), departmentId);
            if (doctor != null && doctor.userId() != null && !doctor.userId().isBlank()) {
                target.add(doctor.userId().trim());
            }
        } catch (RuntimeException ex) {
            log.debug("危急值升级无法解析医生账号: doctorId={}, {}", doctorId, ex.getMessage());
        }
    }

    private long resolveDoctorId(AuthenticatedActor actor) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("医护目录服务不可用", ex);
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (!"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        try {
            return Long.parseLong(identity.doctorId().trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生编号无效");
        }
    }

    /**
     * 危急值展示床号取患者当前床位（encounter.bedId），不用告警行存量快照：
     * 转床/换床后快照床号会串到其他患者（存量串扰）。当前无床位（已出院等）
     * 才回退告警快照，保留历史定位信息。
     */
    private String currentBedNo(CriticalValueAlertEntity alert, InpatientEncounterEntity encounter) {
        if (encounter == null || encounter.getBedId() == null) {
            return alert == null ? null : alert.getBedNo();
        }
        BedEntity bed = bedRepository.selectById(encounter.getBedId());
        return currentBedNo(alert, encounter, bed == null ? null : bed.getBedNo());
    }

    private static String currentBedNo(
            CriticalValueAlertEntity alert, InpatientEncounterEntity encounter, String currentBedNo) {
        if (encounter != null && encounter.getBedId() != null
                && currentBedNo != null && !currentBedNo.isBlank()) {
            return currentBedNo;
        }
        return alert == null ? currentBedNo : alert.getBedNo();
    }

    private Map<Long, String> currentBedNos(List<InpatientEncounterEntity> encounters) {
        List<Long> bedIds = encounters.stream()
                .map(InpatientEncounterEntity::getBedId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (bedIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> bedNoByBedId = new LinkedHashMap<>();
        for (BedEntity bed : bedRepository.selectBatchIds(bedIds)) {
            bedNoByBedId.put(bed.getId(), bed.getBedNo());
        }
        Map<Long, String> bedNoByEncounterId = new LinkedHashMap<>();
        for (InpatientEncounterEntity encounter : encounters) {
            if (encounter.getBedId() != null) {
                bedNoByEncounterId.put(encounter.getId(), bedNoByBedId.get(encounter.getBedId()));
            }
        }
        return bedNoByEncounterId;
    }

    private static CriticalValueAlert toView(CriticalValueAlertEntity row, String bedNo) {
        return new CriticalValueAlert(
                text(row.getId()),
                row.getAlertNo(),
                text(row.getEncounterId()),
                row.getInpatientNo(),
                bedNo,
                row.getSourceType(),
                row.getItemName(),
                row.getValueText(),
                row.getRefRange(),
                offset(row.getReportedAt()),
                offset(row.getDeadlineAt()),
                row.getStatus(),
                row.getEscalated() != null && row.getEscalated() != 0,
                row.getActionNote(),
                text(row.getHandledBy()),
                offset(row.getHandledAt()),
                text(row.getLinkedEmrRecordId()),
                offset(row.getCreatedAt()),
                row.getVersion() == null ? 0 : row.getVersion()
        );
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    private long actorId(AuthenticatedActor actor, long fallback) {
        try {
            return Long.parseLong(actor.userId());
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private static Long optionalId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return ClinicalIds.parseId(raw, label);
    }

    private static String optionalOneOf(String raw, Set<String> allowed, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (!allowed.contains(value)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return value;
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static java.time.OffsetDateTime offset(LocalDateTime value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private void flush() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    private record EscalatedAlert(Long alertId, String alertNo, Long encounterId, String bedCode, String itemName) {
    }
}
