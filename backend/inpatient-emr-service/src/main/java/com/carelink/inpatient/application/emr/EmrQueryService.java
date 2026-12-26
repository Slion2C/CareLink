package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.emr.EmrDocuments.Section;
import com.carelink.inpatient.application.emr.EmrModels.EmrConflict;
import com.carelink.inpatient.application.emr.EmrModels.EmrDiff;
import com.carelink.inpatient.application.emr.EmrModels.EmrEvidence;
import com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.emr.EmrModels.EmrSection;
import com.carelink.inpatient.application.emr.EmrModels.EmrTimelineItem;
import com.carelink.inpatient.application.emr.EmrModels.EmrVersion;
import com.carelink.inpatient.application.emr.EmrModels.PatientEmrTimeline;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrEvidenceEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.carelink.inpatient.interfaces.rest.PageResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class EmrQueryService {

    private final EmrRecordMapper recordMapper;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrEvidenceMapper evidenceMapper;
    private final EmrConflictMapper conflictMapper;
    private final EmrArchiveMapper archiveMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final WardMapper wardMapper;
    private final PatientPort patientPort;
    private final StaffPort staffPort;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;

    public EmrQueryService(
            EmrRecordMapper recordMapper,
            EmrRecordVersionMapper versionMapper,
            EmrEvidenceMapper evidenceMapper,
            EmrConflictMapper conflictMapper,
            EmrArchiveMapper archiveMapper,
            InpatientEncounterMapper encounterMapper,
            WardMapper wardMapper,
            PatientPort patientPort,
            StaffPort staffPort,
            ObjectMapper objectMapper,
            SqlSession sqlSession
    ) {
        this.recordMapper = recordMapper;
        this.versionMapper = versionMapper;
        this.evidenceMapper = evidenceMapper;
        this.conflictMapper = conflictMapper;
        this.archiveMapper = archiveMapper;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.patientPort = patientPort;
        this.staffPort = staffPort;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
    }

    public PageResult<EmrRecord> listInpatient(
            String encounterId,
            String recordType,
            String status,
            LocalDate fromDate,
            LocalDate toDate,
            int page,
            int size
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        WorkstationGuard.assertEmrCategoryAllowed(actor, EmrRules.INPATIENT);
        long id = EmrRules.parseId(encounterId, "住院记录编号");
        int safePage = EmrRules.page(page);
        int safeSize = EmrRules.size(size);
        if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
            throw new DomainExceptions.ValidationException("开始日期不能晚于结束日期");
        }
        flush();
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        QueryWrapper<EmrRecordEntity> query = new QueryWrapper<EmrRecordEntity>()
                .eq("encounter_id", id)
                .eq("emr_category", EmrRules.INPATIENT);
        applyFilters(query, recordType, status, fromDate, toDate);
        return page(query, safePage, safeSize);
    }

    public PageResult<EmrRecord> listOutpatient(String registrationId, String recordType, String status, int page, int size) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        WorkstationGuard.assertEmrCategoryAllowed(actor, EmrRules.OUTPATIENT);
        long id = EmrRules.parseId(registrationId, "挂号单编号");
        int safePage = EmrRules.page(page);
        int safeSize = EmrRules.size(size);
        flush();
        QueryWrapper<EmrRecordEntity> query = new QueryWrapper<EmrRecordEntity>()
                .eq("registration_id", id)
                .eq("emr_category", EmrRules.OUTPATIENT);
        applyFilters(query, recordType, status, null, null);
        return page(query, safePage, safeSize);
    }

    public List<EmrPatientBox> myPatients() {
        AuthenticatedActor actor = ActorContext.requireStaff();
        flush();
        boolean doctorRole = isDoctorRole(actor);
        Long doctorId = doctorRole ? resolveDoctorId(actor) : null;
        if (doctorRole && doctorId == null) {
            return List.of();
        }
        LambdaQueryWrapper<InpatientEncounterEntity> query = new LambdaQueryWrapper<InpatientEncounterEntity>()
                .in(InpatientEncounterEntity::getStatus, List.of("IN_HOSPITAL", "PENDING_DISCHARGE"));
        if (doctorRole) {
            // 管辖 ∪ 本科室在院：新入院患者主治为他人时，本科室住院医师盒子/助手也能看到；
            // 本科室只取登录科室+主科室（EmrPatientScope），不放大到全部授权科室。
            Set<Long> departmentIds = EmrPatientScope.departmentIds(actor, doctorId, staffPort);
            query.and(wrapper -> {
                wrapper.eq(InpatientEncounterEntity::getAttendingDoctorId, doctorId)
                        .or()
                        .eq(InpatientEncounterEntity::getResidentDoctorId, doctorId);
                if (!departmentIds.isEmpty()) {
                    wrapper.or().in(InpatientEncounterEntity::getAdmittingDepartmentId, departmentIds);
                }
            });
        }
        query.orderByDesc(InpatientEncounterEntity::getAdmissionTime)
                .orderByDesc(InpatientEncounterEntity::getId);
        List<InpatientEncounterEntity> encounters = encounterMapper.selectList(query);
        List<EmrPatientBox> boxes = new ArrayList<>();
        Set<Long> seenPatients = new LinkedHashSet<>();
        Map<Long, Boolean> wardAccessCache = new HashMap<>();
        for (InpatientEncounterEntity encounter : encounters) {
            if (!doctorRole && !canAccessEncounter(actor, encounter, wardAccessCache)) {
                continue;
            }
            Long patientId = encounter.getPatientId();
            if (patientId == null || !seenPatients.add(patientId)) {
                continue;
            }
            boxes.add(toPatientBox(encounter));
        }
        return List.copyOf(boxes);
    }

    public PatientEmrTimeline patientTimeline(String patientId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long pid = EmrRules.parseId(patientId, "患者编号");
        flush();
        boolean doctorRole = isDoctorRole(actor);
        Long doctorId = doctorRole ? resolveDoctorId(actor) : null;
        if (doctorRole) {
            if (doctorId == null || !doctorHasPatientRelationship(actor, pid, doctorId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权查看该患者病历时间轴");
            }
        } else if (!actor.hasRole(RoleCode.ADMIN) && !actor.hasRole(RoleCode.QC_OFFICER)) {
            List<InpatientEncounterEntity> relatedEncounters = encounterMapper.selectList(
                    new LambdaQueryWrapper<InpatientEncounterEntity>()
                            .eq(InpatientEncounterEntity::getPatientId, pid));
            boolean accessible = relatedEncounters.stream()
                    .anyMatch(encounter -> canAccessEncounter(actor, encounter));
            if (!accessible) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权查看该患者病历时间轴");
            }
        }

        List<InpatientEncounterEntity> encounters = encounterMapper.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getPatientId, pid)
                        .orderByDesc(InpatientEncounterEntity::getAdmissionTime)
                        .orderByDesc(InpatientEncounterEntity::getId));
        List<EmrRecordEntity> records = new ArrayList<>(recordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, pid)
                .ne(EmrRecordEntity::getStatus, EmrRules.VOID)));
        // 病历书从左到右最新→最旧，与所有病历列表共用 EmrRecordOrdering。
        EmrRecordOrdering.sort(records);
        Map<Long, List<EmrConflictEntity>> unresolvedByRecord = unresolvedConflictsByRecord(records);
        List<EmrTimelineItem> items = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            EmrVersion version = latestVersion(record);
            List<EmrSection> sections = version == null ? List.of() : version.sections();
            List<EmrConflictEntity> conflicts = unresolvedByRecord.getOrDefault(record.getId(), List.of());
            items.add(new EmrTimelineItem(
                    EmrViews.record(record, notice(record)),
                    version == null ? 0 : version.versionNo(),
                    sections,
                    conflicts.size(),
                    conflictSummaries(conflicts)));
        }
        return new PatientEmrTimeline(
                EmrRules.text(pid),
                resolvePatientName(pid, encounters, records),
                items);
    }

    private static final Map<String, String> CONFLICT_SECTION_LABELS = Map.of(
            "diagnosis", "诊断",
            "chiefComplaint", "主诉",
            "presentIllness", "现病史",
            "pastHistory", "既往史",
            "allergyHistory", "过敏史",
            "physicalExam", "体格检查",
            "auxiliaryExam", "辅助检查",
            "treatmentPlan", "处理计划"
    );

    /** 一次批量查询病历时间轴下所有病历的未解冲突，避免按病历 N+1 查询。 */
    private Map<Long, List<EmrConflictEntity>> unresolvedConflictsByRecord(List<EmrRecordEntity> records) {
        if (records.isEmpty()) {
            return Map.of();
        }
        List<Long> recordIds = records.stream()
                .map(EmrRecordEntity::getId)
                .filter(Objects::nonNull)
                .toList();
        if (recordIds.isEmpty()) {
            return Map.of();
        }
        List<EmrConflictEntity> conflicts = conflictMapper.selectList(
                new LambdaQueryWrapper<EmrConflictEntity>()
                        .in(EmrConflictEntity::getRecordId, recordIds)
                        .eq(EmrConflictEntity::getResolved, 0)
                        .orderByAsc(EmrConflictEntity::getId));
        if (conflicts == null || conflicts.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<EmrConflictEntity>> grouped = new HashMap<>();
        for (EmrConflictEntity conflict : conflicts) {
            if (conflict.getRecordId() != null) {
                grouped.computeIfAbsent(conflict.getRecordId(), key -> new ArrayList<>()).add(conflict);
            }
        }
        return grouped;
    }

    private static List<String> conflictSummaries(List<EmrConflictEntity> conflicts) {
        if (conflicts == null || conflicts.isEmpty()) {
            return List.of();
        }
        List<String> summaries = new ArrayList<>();
        for (EmrConflictEntity conflict : conflicts) {
            if (summaries.size() >= 3) {
                break;
            }
            summaries.add(conflictSummary(conflict));
        }
        return List.copyOf(summaries);
    }

    private static String conflictSummary(EmrConflictEntity conflict) {
        String rawCode = conflict.getSectionCode();
        String code = rawCode == null || rawCode.isBlank() ? null : rawCode.trim();
        String section = code == null ? "病历章节" : CONFLICT_SECTION_LABELS.getOrDefault(code, code);
        String wrong = textOrPlaceholder(conflict.getWrongText());
        String actual = textOrPlaceholder(conflict.getActualFact());
        return "「" + section + "」正文「" + wrong + "」与「" + actual + "」不一致";
    }

    private static String textOrPlaceholder(String text) {
        if (text == null || text.isBlank()) {
            return "未记录";
        }
        String trimmed = text.trim();
        return trimmed.length() <= 40 ? trimmed : trimmed.substring(0, 40) + "…";
    }

    /** 同日临床发生顺序权重，统一实现见 {@link EmrRecordOrdering}。 */
    static int clinicalOrderWeight(String recordType) {
        return EmrRecordOrdering.clinicalOrderWeight(recordType);
    }

    private EmrPatientBox toPatientBox(InpatientEncounterEntity encounter) {
        String patientId = EmrRules.text(encounter.getPatientId());
        String encounterId = EmrRules.text(encounter.getId());
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                null,
                encounterId,
                null);
        String patientName = null;
        try {
            PatientPort.PatientBasic basic = patientPort.getPatientBasic(patientId, access);
            patientName = basic == null ? null : basic.patientName();
        } catch (RuntimeException ignored) {
            patientName = null;
        }
        String allergyStatus = null;
        try {
            PatientPort.AllergyProfile profile = patientPort.getAllergies(patientId, access);
            allergyStatus = profile == null ? null : profile.allergyStatus();
        } catch (RuntimeException ignored) {
            allergyStatus = null;
        }
        Long count = recordMapper.selectCount(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, encounter.getPatientId())
                .ne(EmrRecordEntity::getStatus, EmrRules.VOID));
        int recordCount = count == null ? 0 : (int) count.longValue();
        // 患者盒子「最新病历」与病历书首篇一致：同日出院小结优先于补记的入院记录。
        EmrRecordEntity latest = recordMapper.selectOne(EmrRecordOrdering.applyOrder(
                        new QueryWrapper<EmrRecordEntity>()
                                .eq("patient_id", encounter.getPatientId())
                                .ne("status", EmrRules.VOID))
                .last("LIMIT 1"));
        return new EmrPatientBox(
                patientId,
                patientName,
                encounterId,
                encounter.getInpatientNo(),
                EmrRules.text(encounter.getWardId()),
                EmrRules.text(encounter.getBedId()),
                encounter.getAdmissionDiagnosisName(),
                encounter.getAdmissionTime() == null
                        ? null : encounter.getAdmissionTime().atOffset(ZoneOffset.UTC),
                encounter.getStatus(),
                allergyStatus,
                recordCount,
                latest == null ? null : latest.getRecordDate(),
                latest == null ? null : latest.getTitle(),
                latest == null ? null : latest.getStatus(),
                latest == null ? null : latest.getEmrCategory());
    }

    private EmrVersion latestVersion(EmrRecordEntity record) {
        EmrRecordVersionEntity entity = null;
        if (record.getCurrentVersionId() != null) {
            entity = versionMapper.selectById(record.getCurrentVersionId());
            if (entity != null && !Objects.equals(entity.getRecordId(), record.getId())) {
                entity = null;
            }
        }
        if (entity == null) {
            entity = versionMapper.selectOne(new LambdaQueryWrapper<EmrRecordVersionEntity>()
                    .eq(EmrRecordVersionEntity::getRecordId, record.getId())
                    .orderByDesc(EmrRecordVersionEntity::getVersionNo)
                    .last("LIMIT 1"));
        }
        return entity == null ? null : EmrViews.version(objectMapper, entity);
    }

    private String resolvePatientName(
            long patientId,
            List<InpatientEncounterEntity> encounters,
            List<EmrRecordEntity> records
    ) {
        String id = EmrRules.text(patientId);
        try {
            if (!encounters.isEmpty()) {
                String encounterId = EmrRules.text(encounters.get(0).getId());
                if (encounterId != null) {
                    PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                            id,
                            new PatientAccessContext(
                                    PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                                    null,
                                    encounterId,
                                    null));
                    return basic == null ? null : basic.patientName();
                }
            }
            for (EmrRecordEntity record : records) {
                if (record.getRegistrationId() != null) {
                    String registrationId = EmrRules.text(record.getRegistrationId());
                    if (registrationId == null) {
                        continue;
                    }
                    PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                            id,
                            new PatientAccessContext(
                                    PatientAccessContext.PURPOSE_OUTPATIENT,
                                    null,
                                    null,
                                    registrationId));
                    return basic == null ? null : basic.patientName();
                }
            }
        } catch (RuntimeException ignored) {
            return null;
        }
        return null;
    }

    private boolean doctorHasPatientRelationship(AuthenticatedActor actor, long patientId, long doctorId) {
        Long encounterCount = encounterMapper.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getPatientId, patientId)
                .and(wrapper -> wrapper
                        .eq(InpatientEncounterEntity::getAttendingDoctorId, doctorId)
                        .or()
                        .eq(InpatientEncounterEntity::getResidentDoctorId, doctorId)));
        if (encounterCount != null && encounterCount > 0) {
            return true;
        }
        // 与盒子同口径：本科室在院患者可看时间轴；已出院的本科室患者不因科室放行。
        Set<Long> departmentIds = EmrPatientScope.departmentIds(actor, doctorId, staffPort);
        if (!departmentIds.isEmpty()) {
            Long departmentCount = encounterMapper.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                    .eq(InpatientEncounterEntity::getPatientId, patientId)
                    .in(InpatientEncounterEntity::getStatus, List.of("IN_HOSPITAL", "PENDING_DISCHARGE"))
                    .in(InpatientEncounterEntity::getAdmittingDepartmentId, departmentIds));
            if (departmentCount != null && departmentCount > 0) {
                return true;
            }
        }
        Long recordCount = recordMapper.selectCount(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, patientId)
                .and(wrapper -> wrapper
                        .eq(EmrRecordEntity::getAuthorDoctorId, doctorId)
                        .or()
                        .eq(EmrRecordEntity::getSignedBy, doctorId)));
        return recordCount != null && recordCount > 0;
    }

    private static boolean isDoctorRole(AuthenticatedActor actor) {
        return actor.roles().stream().anyMatch(RoleCode::isClinicalDoctor);
    }

    private Long resolveDoctorId(AuthenticatedActor actor) {
        try {
            StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(actor.userId());
            if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()) {
                return null;
            }
            return EmrRules.parseId(identity.doctorId(), "医生编号");
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private boolean canAccessEncounter(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        return canAccessEncounter(actor, encounter, new HashMap<>());
    }

    /**
     * 病区范围校验与 Nursing/Charge/CareLevel 一致：授权范围可能是数字病区 ID，也可能是病区编码
     * （演示登录护士/护士长 wardIds={"W01"}），两者任一命中才放行；跨病区仍拒绝，不放大权限。
     * 只比数字 ID 会让编码授权的护士/护士长患者列表恒为空。
     */
    private boolean canAccessEncounter(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            Map<Long, Boolean> wardAccessCache
    ) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if (encounter == null || encounter.getWardId() == null) {
            return false;
        }
        Long wardId = encounter.getWardId();
        return wardAccessCache.computeIfAbsent(wardId, id -> {
            if (actor.canAccessWard(Long.toString(id))) {
                return true;
            }
            WardEntity ward = wardMapper.selectById(id);
            return ward != null && actor.canAccessWard(ward.getWardCode());
        });
    }

    public EmrRecord get(String recordId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        flush();
        EmrRecordEntity record = requireRecord(EmrRules.parseId(recordId, "病历编号"));
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        return EmrViews.record(record, notice(record));
    }

    public List<EmrVersion> versions(String recordId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long id = EmrRules.parseId(recordId, "病历编号");
        flush();
        EmrRecordEntity record = requireRecord(id);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        return versionMapper.selectList(new LambdaQueryWrapper<EmrRecordVersionEntity>()
                        .eq(EmrRecordVersionEntity::getRecordId, id)
                        .orderByAsc(EmrRecordVersionEntity::getVersionNo))
                .stream()
                .map(version -> EmrViews.version(objectMapper, version))
                .toList();
    }

    public EmrVersion version(String recordId, int versionNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (versionNo < 1) {
            throw new DomainExceptions.ValidationException("版本号必须大于等于 1");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        flush();
        EmrRecordEntity record = requireRecord(id);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        return EmrViews.version(objectMapper, requireVersion(id, versionNo));
    }

    public EmrDiff diff(String recordId, int fromVersion, int toVersion) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (fromVersion < 1 || toVersion < 1) {
            throw new DomainExceptions.ValidationException("版本号必须大于等于 1");
        }
        long id = EmrRules.parseId(recordId, "病历编号");
        flush();
        EmrRecordEntity record = requireRecord(id);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        EmrRecordVersionEntity from = requireVersion(id, fromVersion);
        EmrRecordVersionEntity to = requireVersion(id, toVersion);
        List<Section> left = EmrDocuments.read(objectMapper, from.getContentJson());
        List<Section> right = EmrDocuments.read(objectMapper, to.getContentJson());
        return new EmrDiff(EmrRules.text(id), fromVersion, toVersion, EmrDocuments.diff(left, right));
    }

    public List<EmrEvidence> evidence(String recordId, Integer versionNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long id = EmrRules.parseId(recordId, "病历编号");
        flush();
        EmrRecordEntity record = requireRecord(id);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        long versionId;
        if (versionNo == null) {
            if (record.getCurrentVersionId() == null) {
                throw new DomainExceptions.ResourceNotFoundException("病历版本不存在");
            }
            versionId = record.getCurrentVersionId();
        } else {
            if (versionNo < 1) {
                throw new DomainExceptions.ValidationException("版本号必须大于等于 1");
            }
            versionId = requireVersion(id, versionNo).getId();
        }
        return evidenceMapper.selectList(new LambdaQueryWrapper<EmrEvidenceEntity>()
                        .eq(EmrEvidenceEntity::getVersionId, versionId)
                        .orderByAsc(EmrEvidenceEntity::getId))
                .stream()
                .map(EmrViews::evidence)
                .toList();
    }

    public List<EmrConflict> conflicts(String recordId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long id = EmrRules.parseId(recordId, "病历编号");
        flush();
        EmrRecordEntity record = requireRecord(id);
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        return conflictMapper.selectList(new LambdaQueryWrapper<EmrConflictEntity>()
                        .eq(EmrConflictEntity::getRecordId, id)
                        .orderByDesc(EmrConflictEntity::getCreatedAt)
                        .orderByDesc(EmrConflictEntity::getId))
                .stream()
                .map(EmrViews::conflict)
                .toList();
    }

    private PageResult<EmrRecord> page(QueryWrapper<EmrRecordEntity> query, int page, int size) {
        // 病历列表（质控/编辑器/出院页共用）与病历书同序：补记旧病历不得因创建时间新跳最前。
        EmrRecordOrdering.applyOrder(query);
        Page<EmrRecordEntity> result = recordMapper.selectPage(new Page<>(page, size), query);
        List<EmrRecord> items = result.getRecords().stream()
                .map(record -> EmrViews.record(record, notice(record)))
                .toList();
        return PageResult.of(items, page, size, result.getTotal());
    }

    private static void applyFilters(
            QueryWrapper<EmrRecordEntity> query,
            String recordType,
            String status,
            LocalDate fromDate,
            LocalDate toDate
    ) {
        String type = EmrRules.optionalToken(recordType);
        String state = EmrRules.optionalToken(status);
        if (type != null) {
            query.eq("record_type", type);
        }
        if (state != null) {
            if (!EmrRules.RECORD_STATUSES.contains(state)) {
                throw new DomainExceptions.ValidationException("病历状态不在允许范围内");
            }
            query.eq("status", state);
        }
        if (fromDate != null) {
            query.ge("record_date", fromDate);
        }
        if (toDate != null) {
            query.le("record_date", toDate);
        }
    }

    private EmrRecordEntity requireRecord(long id) {
        EmrRecordEntity entity = recordMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        return entity;
    }

    private EmrRecordVersionEntity requireVersion(long recordId, int versionNo) {
        EmrRecordVersionEntity version = versionMapper.selectOne(new LambdaQueryWrapper<EmrRecordVersionEntity>()
                .eq(EmrRecordVersionEntity::getRecordId, recordId)
                .eq(EmrRecordVersionEntity::getVersionNo, versionNo));
        if (version == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历版本不存在");
        }
        return version;
    }

    private boolean notice(EmrRecordEntity record) {
        if (EmrRules.RETURNED_QC.equals(record.getReviewStage())) {
            return true;
        }
        Long count = archiveMapper.selectCount(new LambdaQueryWrapper<EmrArchiveEntity>()
                .eq(EmrArchiveEntity::getRecordId, record.getId())
                .eq(EmrArchiveEntity::getQcRevisionNotice, 1));
        return count != null && count > 0;
    }

    private void flush() {
        sqlSession.clearCache();
    }
}
