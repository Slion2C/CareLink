package com.carelink.inpatient.application.allergy;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyCreateRequest;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyCreateView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyEventView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyItemView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyProfileView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyReviewRequest;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyReviewView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyUpdateRequest;
import com.carelink.inpatient.application.allergy.AllergyModels.InternalAllergyItem;
import com.carelink.inpatient.application.allergy.AllergyModels.InternalAllergyView;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyEventEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyProfileEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PatientAllergyEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyEventMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyProfileMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientAllergyMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.carelink.inpatient.application.common.PageResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

/**
 * 患者过敏史主域：ALG-01～05 Web 接口与 SH-EMR-01 对李组内部接口。
 */
@Service
public class AllergyService {

    private static final Set<String> ALLERGY_TYPES = Set.of("DRUG", "FOOD", "OTHER");
    private static final Set<String> SEVERITIES = Set.of("MILD", "MODERATE", "SEVERE", "UNKNOWN");
    private static final Set<String> DECISIONS = Set.of("CONFIRMED", "EXCLUDED", "PENDING", "NONE_KNOWN");
    private static final Set<String> INTERNAL_PURPOSES = Set.of("EXAM_DIAGNOSIS", "PHARMACY_REVIEW");
    private static final String STATUS_UNKNOWN = "UNKNOWN";
    private static final String STATUS_NONE_KNOWN = "NONE_KNOWN";
    private static final String STATUS_HAS_ALLERGY = "HAS_ALLERGY";
    private static final String ITEM_PENDING = "PENDING";
    private static final String ITEM_CONFIRMED = "CONFIRMED";
    private static final String ITEM_EXCLUDED = "EXCLUDED";
    private static final String SOURCE_SELF = "SELF_REPORTED";
    private static final String SOURCE_STAFF = "STAFF_RECORDED";
    private static final String SCOPE_SHEN_EMR_READ = "shen.emr:read";
    private static final String SCOPE_INPATIENT_EMR_READ = "inpatient.emr:read";

    private final AllergyProfileMapper profileMapper;
    private final PatientAllergyMapper allergyMapper;
    private final AllergyEventMapper eventMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final InpatientApplicationMapper applicationMapper;
    private final WardRepository wardRepository;
    private final PatientPort patientPort;
    private final StaffPort staffPort;
    private final OutpatientPort outpatientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    public AllergyService(
            AllergyProfileMapper profileMapper,
            PatientAllergyMapper allergyMapper,
            AllergyEventMapper eventMapper,
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            WardRepository wardRepository,
            PatientPort patientPort,
            StaffPort staffPort,
            OutpatientPort outpatientPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.profileMapper = profileMapper;
        this.allergyMapper = allergyMapper;
        this.eventMapper = eventMapper;
        this.encounterRepository = encounterRepository;
        this.applicationMapper = applicationMapper;
        this.wardRepository = wardRepository;
        this.patientPort = patientPort;
        this.staffPort = staffPort;
        this.outpatientPort = outpatientPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public AllergyService(
            AllergyProfileMapper profileMapper,
            PatientAllergyMapper allergyMapper,
            AllergyEventMapper eventMapper,
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            WardRepository wardRepository,
            PatientPort patientPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this(profileMapper, allergyMapper, eventMapper, encounterRepository, applicationMapper,
                wardRepository, patientPort, staffPort, null, idempotencyGuard, objectMapper,
                clock, transactionManager);
    }

    public AllergyProfileView getProfile(
            String patientId,
            String purpose,
            String encounterId,
            String registrationId,
            String applicationId
    ) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long pid = ClinicalIds.parsePositiveId(patientId, "患者编号");
        authorizeReadable(actor, patientId, pid, purpose, encounterId, registrationId, applicationId);
        return readProfileView(pid);
    }

    public AllergyCreateView create(String patientId, String idempotencyKey, AllergyCreateRequest command) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long pid = ClinicalIds.parsePositiveId(patientId, "患者编号");
        boolean patient = actor.hasRole(RoleCode.PATIENT);
        String sourceType;
        if (patient) {
            requireSelf(actor, patientId.trim());
            sourceType = SOURCE_SELF;
        } else {
            requireClinical(actor);
            verifyStaffAccess(actor, patientId.trim(), command == null ? null : command.purpose(),
                    command == null ? null : command.encounterId(),
                    command == null ? null : command.registrationId(),
                    command == null ? null : command.applicationId());
            sourceType = SOURCE_STAFF;
        }
        long actorId = requireActorId(actor);
        String body = idempotentBody(patientId, command);
        return idempotencyGuard.execute(actor.userId(), "ALG-02:" + pid, idempotencyKey, body, () -> {
            ValidatedCreate valid = validateCreate(command);
            return transactionTemplate.execute(status -> createLocked(pid, actorId, sourceType, valid));
        });
    }

    public AllergyReviewView review(String patientId, String idempotencyKey, AllergyReviewRequest command) {
        AuthenticatedActor actor = ActorContext.requireActor();
        if (!isDoctor(actor)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅临床医生可以复核过敏史");
        }
        long pid = ClinicalIds.parsePositiveId(patientId, "患者编号");
        verifyStaffAccess(actor, patientId.trim(), command == null ? null : command.purpose(),
                command == null ? null : command.encounterId(),
                command == null ? null : command.registrationId(),
                command == null ? null : command.applicationId());
        long actorId = requireActorId(actor);
        String body = idempotentBody(patientId, command);
        return idempotencyGuard.execute(actor.userId(), "ALG-03:" + pid, idempotencyKey, body, () -> {
            ValidatedReview valid = validateReview(command);
            return transactionTemplate.execute(status -> reviewLocked(pid, actorId, valid));
        });
    }

    public AllergyProfileView update(
            String patientId,
            String allergyId,
            String idempotencyKey,
            AllergyUpdateRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireActor();
        long pid = ClinicalIds.parsePositiveId(patientId, "患者编号");
        long aid = ClinicalIds.parsePositiveId(allergyId, "过敏明细编号");
        boolean patient = actor.hasRole(RoleCode.PATIENT);
        if (patient) {
            requireSelf(actor, patientId.trim());
        } else {
            requireClinical(actor);
            verifyStaffAccess(actor, patientId.trim(), command == null ? null : command.purpose(),
                    command == null ? null : command.encounterId(),
                    command == null ? null : command.registrationId(),
                    command == null ? null : command.applicationId());
        }
        long actorId = requireActorId(actor);
        String body = idempotentBody(patientId + "|" + allergyId, command);
        return idempotencyGuard.execute(actor.userId(), "ALG-04:" + pid + ":" + aid, idempotencyKey, body, () -> {
            ValidatedUpdate valid = validateUpdate(command);
            return transactionTemplate.execute(status -> updateLocked(pid, aid, actorId, patient, valid));
        });
    }

    public PageResult<AllergyEventView> history(
            String patientId,
            String allergyId,
            String purpose,
            String encounterId,
            String registrationId,
            String applicationId,
            Integer page,
            Integer size
    ) {
        AuthenticatedActor actor = ActorContext.requireActor();
        if (!isDoctor(actor)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅临床医生可以查询过敏史历史");
        }
        long pid = ClinicalIds.parsePositiveId(patientId, "患者编号");
        verifyStaffAccess(actor, patientId.trim(), purpose, encounterId, registrationId, applicationId);
        int safePage = page == null ? 1 : page;
        int safeSize = size == null ? 20 : size;
        if (safePage < 1 || safeSize < 1 || safeSize > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须在 page>=1、1<=size<=100 范围内");
        }
        LambdaQueryWrapper<AllergyEventEntity> query = new LambdaQueryWrapper<AllergyEventEntity>()
                .eq(AllergyEventEntity::getPatientId, pid)
                .orderByDesc(AllergyEventEntity::getProfileVersion)
                .orderByDesc(AllergyEventEntity::getId);
        if (allergyId != null && !allergyId.isBlank()) {
            query.eq(AllergyEventEntity::getAllergyId, ClinicalIds.parsePositiveId(allergyId, "过敏明细编号"));
        }
        Page<AllergyEventEntity> result = eventMapper.selectPage(new Page<>(safePage, safeSize), query);
        List<AllergyEventView> items = result.getRecords().stream().map(this::toEventView).toList();
        return PageResult.of(items, safePage, safeSize, result.getTotal());
    }

    public InternalAllergyView internalGet(String patientId, String purpose, String registrationId) {
        AuthenticatedActor actor = ActorContext.requireActor();
        if (!actor.hasScope(SCOPE_SHEN_EMR_READ) && !actor.hasScope(SCOPE_INPATIENT_EMR_READ)) {
            throw new DomainExceptions.AccessDeniedForResourceException("缺少内部服务 scope: " + SCOPE_SHEN_EMR_READ);
        }
        String trimmedPurpose = ClinicalIds.requiredText(purpose, "purpose");
        if (!INTERNAL_PURPOSES.contains(trimmedPurpose)) {
            throw new DomainExceptions.ValidationException("purpose 必须为 EXAM_DIAGNOSIS 或 PHARMACY_REVIEW");
        }
        ClinicalIds.requiredText(registrationId, "registrationId");
        long pid = ClinicalIds.parsePositiveId(patientId, "患者编号");
        AllergyProfileEntity profile = profileMapper.selectById(pid);
        List<PatientAllergyEntity> confirmed = allergyMapper.selectList(new LambdaQueryWrapper<PatientAllergyEntity>()
                .eq(PatientAllergyEntity::getPatientId, pid)
                .eq(PatientAllergyEntity::getStatus, ITEM_CONFIRMED)
                .orderByAsc(PatientAllergyEntity::getId));
        List<InternalAllergyItem> items = confirmed.stream().map(row -> new InternalAllergyItem(
                Long.toString(row.getId()),
                row.getAllergyType(),
                row.getAllergenName(),
                row.getReaction(),
                row.getSeverity(),
                row.getSourceType(),
                row.getStatus()
        )).toList();
        String status = profile == null ? STATUS_UNKNOWN : profile.getAllergyStatus();
        int version = profile == null || profile.getVersion() == null ? 0 : profile.getVersion();
        return new InternalAllergyView(Long.toString(pid), status, version, items);
    }

    private AllergyCreateView createLocked(long patientId, long actorId, String sourceType, ValidatedCreate valid) {
        LocalDateTime now = now();
        AllergyProfileEntity profile = lockOrInitProfile(patientId, now);
        PatientAllergyEntity row = new PatientAllergyEntity();
        row.setPatientId(patientId);
        row.setAllergyType(valid.allergyType());
        row.setAllergenName(valid.allergenName());
        row.setReaction(valid.reaction());
        row.setSeverity(valid.severity());
        row.setSourceType(sourceType);
        row.setStatus(ITEM_PENDING);
        row.setRecordedBy(actorId);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        allergyMapper.insert(row);
        String newStatus = countConfirmed(patientId) > 0 ? STATUS_HAS_ALLERGY : STATUS_UNKNOWN;
        int newVersion = updateProfileStatus(patientId, profile.getVersion(), newStatus, null, null, false, now);
        profile.setAllergyStatus(newStatus);
        profile.setVersion(newVersion);
        profile.setUpdatedAt(now);
        List<PatientAllergyEntity> items = allItems(patientId);
        insertEvent(patientId, row.getId(), newVersion, "CREATE", actorId, null, snapshot(patientId, newStatus, newVersion, items));
        return new AllergyCreateView(Long.toString(patientId), Long.toString(row.getId()), ITEM_PENDING,
                newStatus, newVersion);
    }

    private AllergyReviewView reviewLocked(long patientId, long actorId, ValidatedReview valid) {
        LocalDateTime now = now();
        AllergyProfileEntity profile = lockOrInitProfile(patientId, now);
        if (valid.version() != profile.getVersion()) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "过敏档案版本不一致，请刷新后重试");
        }
        String decision = valid.decision();
        String targetStatus;
        Long targetAllergyId = null;
        if ("NONE_KNOWN".equals(decision)) {
            long activeCount = allergyMapper.selectCount(new LambdaQueryWrapper<PatientAllergyEntity>()
                    .eq(PatientAllergyEntity::getPatientId, patientId)
                    .in(PatientAllergyEntity::getStatus, ITEM_PENDING, ITEM_CONFIRMED));
            if (activeCount > 0) {
                throw new DomainExceptions.StateConflictException("仍存在待核或已确认过敏项，不能标记无已知过敏");
            }
            targetStatus = STATUS_NONE_KNOWN;
        } else {
            long allergyId = ClinicalIds.parsePositiveId(valid.allergyId(), "过敏明细编号");
            PatientAllergyEntity row = allergyMapper.selectById(allergyId);
            if (row == null || !Long.valueOf(patientId).equals(row.getPatientId())) {
                throw new DomainExceptions.ResourceNotFoundException("过敏明细不存在: " + valid.allergyId());
            }
            if ("CONFIRMED".equals(decision)) {
                if (!ITEM_PENDING.equals(row.getStatus())) {
                    throw new DomainExceptions.StateConflictException("仅待核过敏项可以确认");
                }
                updateAllergyStatus(allergyId, ITEM_CONFIRMED, actorId, now);
                targetStatus = STATUS_HAS_ALLERGY;
            } else if ("EXCLUDED".equals(decision)) {
                if (!ITEM_PENDING.equals(row.getStatus())) {
                    throw new DomainExceptions.StateConflictException("仅待核过敏项可以排除");
                }
                updateAllergyStatus(allergyId, ITEM_EXCLUDED, actorId, now);
                targetStatus = countConfirmed(patientId) > 0 ? STATUS_HAS_ALLERGY : STATUS_UNKNOWN;
            } else if ("PENDING".equals(decision)) {
                if (!ITEM_CONFIRMED.equals(row.getStatus())) {
                    throw new DomainExceptions.StateConflictException("仅已确认过敏项可以撤回复核");
                }
                updateAllergyStatus(allergyId, ITEM_PENDING, actorId, now);
                targetStatus = countConfirmed(patientId) > 0 ? STATUS_HAS_ALLERGY : STATUS_UNKNOWN;
            } else {
                throw new DomainExceptions.ValidationException("不支持的复核决定");
            }
            targetAllergyId = allergyId;
        }
        int newVersion = updateProfileStatus(patientId, profile.getVersion(), targetStatus, actorId, now, true, now);
        profile.setAllergyStatus(targetStatus);
        profile.setVersion(newVersion);
        profile.setReviewedBy(actorId);
        profile.setReviewedAt(now);
        profile.setUpdatedAt(now);
        List<PatientAllergyEntity> items = allItems(patientId);
        insertEvent(patientId, targetAllergyId, newVersion, "REVIEW_" + decision, actorId, valid.reason(),
                snapshot(patientId, targetStatus, newVersion, items));
        String responseStatus = targetAllergyId == null ? null : decision;
        return new AllergyReviewView(Long.toString(patientId), targetStatus, newVersion,
                targetAllergyId == null ? null : Long.toString(targetAllergyId), responseStatus, toOffset(now));
    }

    private AllergyProfileView updateLocked(
            long patientId,
            long allergyId,
            long actorId,
            boolean patient,
            ValidatedUpdate valid
    ) {
        LocalDateTime now = now();
        AllergyProfileEntity profile = lockOrInitProfile(patientId, now);
        PatientAllergyEntity row = allergyMapper.selectById(allergyId);
        if (row == null || !Long.valueOf(patientId).equals(row.getPatientId())) {
            throw new DomainExceptions.ResourceNotFoundException("过敏明细不存在: " + allergyId);
        }
        if (patient
                && (!SOURCE_SELF.equals(row.getSourceType()) || !Long.valueOf(actorId).equals(row.getRecordedBy()))) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者只能修改本人自报的过敏记录");
        }
        if (valid.version() != profile.getVersion()) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                    "过敏档案版本不一致，请刷新后重试");
        }
        if (!ITEM_PENDING.equals(row.getStatus())) {
            throw new DomainExceptions.StateConflictException("仅待核过敏项可以修改");
        }
        String mergedType = valid.allergyType() != null ? valid.allergyType() : row.getAllergyType();
        String mergedName = valid.allergenName() != null ? valid.allergenName() : row.getAllergenName();
        String mergedReaction = valid.reactionProvided() ? valid.reaction() : row.getReaction();
        String mergedSeverity = valid.severity() != null ? valid.severity() : row.getSeverity();
        int updated = allergyMapper.update(null, new LambdaUpdateWrapper<PatientAllergyEntity>()
                .eq(PatientAllergyEntity::getId, allergyId)
                .set(PatientAllergyEntity::getAllergyType, mergedType)
                .set(PatientAllergyEntity::getAllergenName, mergedName)
                .set(PatientAllergyEntity::getReaction, mergedReaction)
                .set(PatientAllergyEntity::getSeverity, mergedSeverity)
                .set(PatientAllergyEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("过敏明细已被并发修改");
        }
        int newVersion = profile.getVersion() + 1;
        int profileUpdated = profileMapper.update(null, new LambdaUpdateWrapper<AllergyProfileEntity>()
                .eq(AllergyProfileEntity::getPatientId, patientId)
                .eq(AllergyProfileEntity::getVersion, profile.getVersion())
                .set(AllergyProfileEntity::getVersion, newVersion)
                .set(AllergyProfileEntity::getUpdatedAt, now));
        if (profileUpdated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("过敏档案已被并发修改");
        }
        List<PatientAllergyEntity> items = allItems(patientId);
        insertEvent(patientId, allergyId, newVersion, "UPDATE", actorId, null,
                snapshot(patientId, profile.getAllergyStatus(), newVersion, items));
        return readProfileView(patientId);
    }

    private void updateAllergyStatus(long allergyId, String status, long actorId, LocalDateTime now) {
        int updated = allergyMapper.update(null, new LambdaUpdateWrapper<PatientAllergyEntity>()
                .eq(PatientAllergyEntity::getId, allergyId)
                .set(PatientAllergyEntity::getStatus, status)
                .set(PatientAllergyEntity::getReviewedBy, actorId)
                .set(PatientAllergyEntity::getReviewedAt, now)
                .set(PatientAllergyEntity::getUpdatedAt, now));
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("过敏明细已被并发修改");
        }
    }

    private int updateProfileStatus(
            long patientId,
            int expectedVersion,
            String status,
            Long reviewedBy,
            LocalDateTime reviewedAt,
            boolean updateReviewer,
            LocalDateTime now
    ) {
        int newVersion = expectedVersion + 1;
        LambdaUpdateWrapper<AllergyProfileEntity> update = new LambdaUpdateWrapper<AllergyProfileEntity>()
                .eq(AllergyProfileEntity::getPatientId, patientId)
                .eq(AllergyProfileEntity::getVersion, expectedVersion)
                .set(AllergyProfileEntity::getAllergyStatus, status)
                .set(AllergyProfileEntity::getVersion, newVersion)
                .set(AllergyProfileEntity::getUpdatedAt, now);
        if (updateReviewer) {
            update.set(AllergyProfileEntity::getReviewedBy, reviewedBy)
                    .set(AllergyProfileEntity::getReviewedAt, reviewedAt);
        }
        int updated = profileMapper.update(null, update);
        if (updated != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("过敏档案已被并发修改");
        }
        return newVersion;
    }

    private AllergyProfileEntity lockOrInitProfile(long patientId, LocalDateTime now) {
        AllergyProfileEntity profile = profileMapper.selectForUpdate(patientId);
        if (profile != null) {
            return profile;
        }
        AllergyProfileEntity created = new AllergyProfileEntity();
        created.setPatientId(patientId);
        created.setAllergyStatus(STATUS_UNKNOWN);
        created.setVersion(0);
        created.setUpdatedAt(now);
        try {
            profileMapper.insert(created);
            return created;
        } catch (DuplicateKeyException ex) {
            AllergyProfileEntity raced = profileMapper.selectForUpdate(patientId);
            if (raced == null) {
                throw new DomainExceptions.StateConflictException("过敏档案初始化并发冲突");
            }
            return raced;
        }
    }

    private long countConfirmed(long patientId) {
        return allergyMapper.selectCount(new LambdaQueryWrapper<PatientAllergyEntity>()
                .eq(PatientAllergyEntity::getPatientId, patientId)
                .eq(PatientAllergyEntity::getStatus, ITEM_CONFIRMED));
    }

    private List<PatientAllergyEntity> allItems(long patientId) {
        return allergyMapper.selectList(new LambdaQueryWrapper<PatientAllergyEntity>()
                .eq(PatientAllergyEntity::getPatientId, patientId)
                .orderByAsc(PatientAllergyEntity::getId));
    }

    private void insertEvent(
            long patientId,
            Long allergyId,
            int profileVersion,
            String action,
            long actorUserId,
            String reason,
            String snapshot
    ) {
        AllergyEventEntity event = new AllergyEventEntity();
        event.setPatientId(patientId);
        event.setAllergyId(allergyId);
        event.setProfileVersion(profileVersion);
        event.setAction(action);
        event.setActorUserId(actorUserId);
        event.setReason(reason);
        event.setSnapshot(snapshot);
        event.setCreatedAt(now());
        eventMapper.insert(event);
    }

    private String snapshot(long patientId, String status, int version, List<PatientAllergyEntity> items) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("patientId", Long.toString(patientId));
        root.put("allergyStatus", status);
        root.put("version", version);
        ArrayNode array = root.putArray("items");
        for (PatientAllergyEntity row : items) {
            ObjectNode node = array.addObject();
            node.put("allergyId", Long.toString(row.getId()));
            node.put("allergyType", row.getAllergyType());
            node.put("allergenName", row.getAllergenName());
            node.put("reaction", row.getReaction());
            node.put("severity", row.getSeverity());
            node.put("sourceType", row.getSourceType());
            node.put("status", row.getStatus());
        }
        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("过敏快照序列化失败", ex);
        }
    }

    private AllergyProfileView readProfileView(long patientId) {
        AllergyProfileEntity profile = profileMapper.selectById(patientId);
        if (profile == null) {
            return new AllergyProfileView(Long.toString(patientId), STATUS_UNKNOWN, 0, null, null, null, List.of());
        }
        List<PatientAllergyEntity> rows = allergyMapper.selectList(new LambdaQueryWrapper<PatientAllergyEntity>()
                .eq(PatientAllergyEntity::getPatientId, patientId)
                .in(PatientAllergyEntity::getStatus, ITEM_CONFIRMED, ITEM_PENDING)
                .orderByAsc(PatientAllergyEntity::getId));
        List<AllergyItemView> items = rows.stream().map(this::toItemView).toList();
        return new AllergyProfileView(
                Long.toString(patientId),
                profile.getAllergyStatus(),
                profile.getVersion() == null ? 0 : profile.getVersion(),
                idText(profile.getReviewedBy()),
                toOffset(profile.getReviewedAt()),
                toOffset(profile.getUpdatedAt()),
                items
        );
    }

    private AllergyItemView toItemView(PatientAllergyEntity row) {
        return new AllergyItemView(
                Long.toString(row.getId()),
                row.getAllergyType(),
                row.getAllergenName(),
                row.getReaction(),
                row.getSeverity(),
                row.getSourceType(),
                row.getStatus(),
                idText(row.getRecordedBy()),
                idText(row.getReviewedBy()),
                toOffset(row.getReviewedAt()),
                toOffset(row.getCreatedAt()),
                toOffset(row.getUpdatedAt())
        );
    }

    /** 审计操作人姓名：按 userId 查账号真实姓名，查不到返回 null 由前端兜底，绝不回显编号。 */
    private String actorName(Long actorUserId) {
        if (actorUserId == null) {
            return null;
        }
        try {
            StaffPort.UserBrief user = staffPort.getUser(Long.toString(actorUserId));
            String name = user == null ? null : user.realName();
            return name == null || name.isBlank() ? null : name.trim();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private AllergyEventView toEventView(AllergyEventEntity row) {
        JsonNode snapshot = ConfigJson.read(objectMapper, row.getSnapshot());
        return new AllergyEventView(
                Long.toString(row.getId()),
                Long.toString(row.getPatientId()),
                idText(row.getAllergyId()),
                row.getProfileVersion() == null ? 0 : row.getProfileVersion(),
                row.getAction(),
                idText(row.getActorUserId()),
                actorName(row.getActorUserId()),
                row.getReason(),
                snapshot,
                toOffset(row.getCreatedAt())
        );
    }

    private void authorizeReadable(
            AuthenticatedActor actor,
            String rawPatientId,
            long patientId,
            String purpose,
            String encounterId,
            String registrationId,
            String applicationId
    ) {
        if (actor.hasRole(RoleCode.PATIENT)) {
            requireSelf(actor, rawPatientId.trim());
            return;
        }
        requireClinical(actor);
        verifyStaffAccess(actor, rawPatientId.trim(), purpose, encounterId, registrationId, applicationId);
    }

    private void requireClinical(AuthenticatedActor actor) {
        if (!isClinical(actor)) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前角色无权访问过敏史");
        }
    }

    private static boolean isClinical(AuthenticatedActor actor) {
        return actor.hasRole(RoleCode.DOCTOR)
                || actor.hasRole(RoleCode.RESIDENT)
                || actor.hasRole(RoleCode.ATTENDING)
                || actor.hasRole(RoleCode.CHIEF)
                || actor.hasRole(RoleCode.NURSE)
                || actor.hasRole(RoleCode.HEAD_NURSE)
                || actor.hasRole(RoleCode.QC_OFFICER);
    }

    private static boolean isDoctor(AuthenticatedActor actor) {
        return actor.roles().stream().anyMatch(RoleCode::isClinicalDoctor);
    }

    private void requireSelf(AuthenticatedActor actor, String patientId) {
        PatientPort.SelfCheckResult result;
        try {
            result = patientPort.verifySelf(patientId, actor.userId());
        } catch (DomainExceptions.ExternalServiceException | DomainExceptions.AccessDeniedForResourceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者本人关系校验失败", ex);
        }
        if (result == null || !result.isSelf()) {
            throw new DomainExceptions.AccessDeniedForResourceException("只能访问本人的过敏史");
        }
    }

    private PatientAccessContext verifyStaffAccess(
            AuthenticatedActor actor,
            String patientId,
            String purpose,
            String encounterId,
            String registrationId,
            String applicationId
    ) {
        String normalizedPurpose = ClinicalIds.requiredText(purpose, "purpose");
        WorkstationGuard.assertAllergyPurposeAllowed(actor, normalizedPurpose);
        PatientAccessContext context;
        boolean localResponsible = false;
        switch (normalizedPurpose) {
            case PatientAccessContext.PURPOSE_INPATIENT_RECORD, PatientAccessContext.PURPOSE_NURSING -> {
                String encText = ClinicalIds.requiredText(encounterId, "encounterId");
                long encId = ClinicalIds.parsePositiveId(encText, "住院记录编号");
                InpatientEncounterEntity encounter = encounterRepository.selectById(encId);
                if (encounter == null) {
                    throw new DomainExceptions.ValidationException("住院记录不存在或编号无效");
                }
                if (encounter.getPatientId() == null || !Long.toString(encounter.getPatientId()).equals(patientId)) {
                    throw new DomainExceptions.AccessDeniedForResourceException("住院记录与患者不匹配");
                }
                WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
                // 与住院病历/医嘱读口径一致：责任主治/住院医师/责任护士放行，
                // 不只按病区/科室（登录科室与本地病区科室主数据未对齐时责任医生会被误伤）。
                ClinicalAccess.assertEncounterRead(
                        actor,
                        encounter,
                        ward == null ? null : ward.getWardCode(),
                        staffPort,
                        "无权访问该患者的住院数据"
                );
                localResponsible = isLocalResponsible(actor, encounter);
                context = new PatientAccessContext(normalizedPurpose, null, encText, null);
            }
            case PatientAccessContext.PURPOSE_OUTPATIENT -> {
                String regText = ClinicalIds.requiredText(registrationId, "registrationId");
                boolean privileged = actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER);
                if (!privileged && !isDoctor(actor)) {
                    throw new DomainExceptions.AccessDeniedForResourceException("当前角色无权访问门诊过敏史");
                }
                if (outpatientPort != null && !privileged) {
                    OutpatientPort.RegistrationSummary summary =
                            outpatientPort.getRegistrationSummary(regText, patientId);
                    if (summary == null) {
                        throw new DomainExceptions.AccessDeniedForResourceException("挂号单不存在或无权访问该患者过敏史");
                    }
                    if (summary.patientId() == null || !summary.patientId().trim().equals(patientId)) {
                        throw new DomainExceptions.AccessDeniedForResourceException("挂号单与患者不匹配");
                    }
                    Long doctorId = ClinicalAccess.resolveDoctorId(actor, staffPort);
                    if (doctorId == null || summary.doctorId() == null
                            || !Long.toString(doctorId).equals(summary.doctorId().trim())) {
                        throw new DomainExceptions.AccessDeniedForResourceException("当前医生不是该挂号单的接诊医生，无权访问门诊过敏史");
                    }
                    localResponsible = true;
                } else if (privileged) {
                    localResponsible = true;
                }
                context = new PatientAccessContext(normalizedPurpose, null, null, regText);
            }
            case PatientAccessContext.PURPOSE_INPATIENT_APPLICATION -> {
                String appText = ClinicalIds.requiredText(applicationId, "applicationId");
                long appId = ClinicalIds.parsePositiveId(appText, "住院申请编号");
                InpatientApplicationEntity application = applicationMapper.selectById(appId);
                if (application == null) {
                    throw new DomainExceptions.ValidationException("住院申请不存在或编号无效");
                }
                if (application.getPatientId() == null
                        || !Long.toString(application.getPatientId()).equals(patientId)) {
                    throw new DomainExceptions.AccessDeniedForResourceException("住院申请与患者不匹配");
                }
                assertApplicationAccess(actor, application);
                localResponsible = true;
                context = new PatientAccessContext(normalizedPurpose, appText, null, null);
            }
            default -> throw new DomainExceptions.ValidationException("不支持的患者访问 purpose: " + normalizedPurpose);
        }
        PatientPort.AccessCheckResult result;
        try {
            result = patientPort.verifyAccess(patientId, context);
        } catch (DomainExceptions.ExternalServiceException
                 | DomainExceptions.AccessDeniedForResourceException
                 | DomainExceptions.ResourceNotFoundException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("患者访问校验失败", ex);
        }
        if (result == null || !result.allowed()) {
            // 过敏史为沈组主域：住院场景下本地住院记录与责任关系已确立访问依据，
            // 余组患者主数据未同步该患者时 verify-access 返回 allowed=false，
            // 责任医生/护士、护士病区级读与管理员/质控回落本地判定；仅科室放行者仍以余组校验为准。
            if (!localResponsible) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权访问该患者过敏史");
            }
        }
        if (result != null && result.patientId() != null && !patientId.equals(result.patientId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者访问校验结果不匹配");
        }
        return context;
    }

    private void assertApplicationAccess(AuthenticatedActor actor, InpatientApplicationEntity application) {
        if (actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        Long actorId = tryActorId(actor);
        String departmentId = actor.departmentId() == null ? null : actor.departmentId().trim();
        boolean departmentMatch = departmentId != null && !departmentId.isEmpty()
                && (departmentId.equals(idText(application.getApplicantDepartmentId()))
                || departmentId.equals(idText(application.getTargetDepartmentId())));
        if (isDoctor(actor)) {
            Long doctorId = currentDoctorId(actor);
            boolean creator = (actorId != null && actorId.equals(application.getCreatedBy()))
                    || (actorId != null && actorId.equals(application.getApplicantDoctorId()))
                    || (doctorId != null && doctorId.equals(application.getApplicantDoctorId()));
            if (!creator && !departmentMatch) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权访问该住院申请");
            }
            return;
        }
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)) {
            if (departmentMatch || ClinicalAccess.isNurseWardReader(actor)) {
                return;
            }
            if (application.getCurrentEncounterId() != null) {
                InpatientEncounterEntity encounter = encounterRepository.selectById(application.getCurrentEncounterId());
                if (encounter != null && ((encounter.getWardId() != null
                        && actor.canAccessWard(Long.toString(encounter.getWardId())))
                        || isLocalResponsible(actor, encounter))) {
                    return;
                }
            }
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该住院申请");
        }
        throw new DomainExceptions.AccessDeniedForResourceException("当前角色无权访问该住院申请");
    }

    /** 本地住院访问依据：管理员/质控、显式授权病区或护士病区级读（已落本地病区），或责任主治/住院医师/责任护士本人。 */
    private boolean isLocalResponsible(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if (encounter.getWardId() != null) {
            if (actor.canAccessWard(Long.toString(encounter.getWardId()))
                    || ClinicalAccess.isNurseWardReader(actor)) {
                return true;
            }
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            if (ward != null && ward.getWardCode() != null && actor.canAccessWard(ward.getWardCode())) {
                return true;
            }
        }
        Long doctorId = currentDoctorId(actor);
        if (doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                || doctorId.equals(encounter.getResidentDoctorId()))) {
            return true;
        }
        Long nurseId = ClinicalAccess.resolveNurseId(actor, staffPort);
        return nurseId != null && nurseId.equals(encounter.getPrimaryNurseId());
    }

    private Long currentDoctorId(AuthenticatedActor actor) {
        try {
            StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(actor.userId());
            if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()) {
                return null;
            }
            return Long.parseLong(identity.doctorId().trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static Long tryActorId(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private ValidatedCreate validateCreate(AllergyCreateRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("过敏记录请求不能为空");
        }
        String allergyType = oneOf(command.allergyType(), ALLERGY_TYPES, "过敏类型");
        String allergenName = ClinicalIds.requiredText(command.allergenName(), "过敏原名称");
        if (allergenName.length() > 128) {
            throw new DomainExceptions.ValidationException("过敏原名称不能超过 128 字");
        }
        String reaction = optional(command.reaction());
        if (reaction != null && reaction.length() > 500) {
            throw new DomainExceptions.ValidationException("过敏反应描述不能超过 500 字");
        }
        String severity = command.severity() == null || command.severity().isBlank()
                ? "UNKNOWN"
                : oneOf(command.severity(), SEVERITIES, "严重度");
        return new ValidatedCreate(allergyType, allergenName, reaction, severity);
    }

    private ValidatedReview validateReview(AllergyReviewRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("过敏复核请求不能为空");
        }
        if (command.version() == null || command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        String decision = oneOf(command.decision(), DECISIONS, "复核决定");
        if ("NONE_KNOWN".equals(decision)) {
            if (command.allergyId() != null && !command.allergyId().isBlank()) {
                throw new DomainExceptions.ValidationException("decision=NONE_KNOWN 时 allergyId 必须为空");
            }
        } else if (command.allergyId() == null || command.allergyId().isBlank()) {
            throw new DomainExceptions.ValidationException("decision=" + decision + " 时 allergyId 必填");
        }
        String reason = optional(command.reason());
        if (reason != null && reason.length() > 500) {
            throw new DomainExceptions.ValidationException("复核原因不能超过 500 字");
        }
        return new ValidatedReview(command.version(), decision, command.allergyId(), reason);
    }

    private ValidatedUpdate validateUpdate(AllergyUpdateRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("过敏修改请求不能为空");
        }
        if (command.version() == null || command.version() < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        boolean provided = command.allergyType() != null || command.allergenName() != null
                || command.reaction() != null || command.severity() != null;
        if (!provided) {
            throw new DomainExceptions.ValidationException("至少需要修改一项可编辑字段");
        }
        String allergyType = command.allergyType() == null
                ? null : oneOf(command.allergyType(), ALLERGY_TYPES, "过敏类型");
        String allergenName = null;
        if (command.allergenName() != null) {
            allergenName = ClinicalIds.requiredText(command.allergenName(), "过敏原名称");
            if (allergenName.length() > 128) {
                throw new DomainExceptions.ValidationException("过敏原名称不能超过 128 字");
            }
        }
        boolean reactionProvided = command.reaction() != null;
        String reaction = null;
        if (reactionProvided) {
            reaction = optional(command.reaction());
            if (reaction != null && reaction.length() > 500) {
                throw new DomainExceptions.ValidationException("过敏反应描述不能超过 500 字");
            }
        }
        String severity = command.severity() == null
                ? null : oneOf(command.severity(), SEVERITIES, "严重度");
        return new ValidatedUpdate(command.version(), allergyType, allergenName, reaction, reactionProvided, severity);
    }

    private String idempotentBody(String prefix, Object command) {
        try {
            return prefix + "|" + objectMapper.writeValueAsString(command);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private long requireActorId(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ValidationException("当前账号编号无效");
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static OffsetDateTime toOffset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String idText(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private static String optional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String oneOf(String value, Set<String> allowed, String label) {
        String text = ClinicalIds.requiredText(value, label);
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
    }

    private record ValidatedCreate(String allergyType, String allergenName, String reaction, String severity) {
    }

    private record ValidatedReview(int version, String decision, String allergyId, String reason) {
    }

    private record ValidatedUpdate(
            int version,
            String allergyType,
            String allergenName,
            String reaction,
            boolean reactionProvided,
            String severity
    ) {
    }
}
