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
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrEvidenceEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrConflictMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.carelink.inpatient.application.common.PageResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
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

    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrEvidenceMapper evidenceMapper;
    private final EmrConflictMapper conflictMapper;
    private final EmrArchiveMapper archiveMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
    private final BedRepository bedRepository;
    private final PatientPort patientPort;
    private final StaffPort staffPort;
    private final OutpatientPort outpatientPort;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper taskMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTaskMapper(
            com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper taskMapper) {
        this.taskMapper = taskMapper;
    }

    @Autowired
    public EmrQueryService(
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            EmrEvidenceMapper evidenceMapper,
            EmrConflictMapper conflictMapper,
            EmrArchiveMapper archiveMapper,
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            BedRepository bedRepository,
            PatientPort patientPort,
            StaffPort staffPort,
            OutpatientPort outpatientPort,
            ObjectMapper objectMapper,
            SqlSession sqlSession
    ) {
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.evidenceMapper = evidenceMapper;
        this.conflictMapper = conflictMapper;
        this.archiveMapper = archiveMapper;
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
        this.bedRepository = bedRepository;
        this.patientPort = patientPort;
        this.staffPort = staffPort;
        this.outpatientPort = outpatientPort;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
    }

    /** 兼容既有直接构造：无门诊端口时门诊病历只按作者/科室判范围。 */
    public EmrQueryService(
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            EmrEvidenceMapper evidenceMapper,
            EmrConflictMapper conflictMapper,
            EmrArchiveMapper archiveMapper,
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            PatientPort patientPort,
            StaffPort staffPort,
            ObjectMapper objectMapper,
            SqlSession sqlSession
    ) {
        this(emrRecordRepository, versionMapper, evidenceMapper, conflictMapper, archiveMapper,
                encounterRepository, wardRepository, null, patientPort, staffPort, null, objectMapper, sqlSession);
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
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        assertEncounterRead(actor, encounter);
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
        assertOutpatientListRead(actor, id);
        QueryWrapper<EmrRecordEntity> query = new QueryWrapper<EmrRecordEntity>()
                .eq("registration_id", id)
                .eq("emr_category", EmrRules.OUTPATIENT);
        applyFilters(query, recordType, status, null, null);
        return page(query, safePage, safeSize);
    }

    public List<EmrPatientBox> myPatients() {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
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
        List<InpatientEncounterEntity> encounters = encounterRepository.selectList(query);
        List<InpatientEncounterEntity> visible = new ArrayList<>();
        Set<Long> seenPatients = new LinkedHashSet<>();
        Map<Long, Boolean> wardAccessCache = new HashMap<>();
        Long nurseId = doctorRole ? null : ClinicalAccess.resolveNurseId(actor, staffPort);
        java.util.Set<Long> assignedEncounterIds = assignedEncounterIds(nurseId);
        for (InpatientEncounterEntity encounter : encounters) {
            if (!doctorRole && !canAccessEncounter(actor, encounter, wardAccessCache, nurseId, assignedEncounterIds)) {
                continue;
            }
            Long patientId = encounter.getPatientId();
            if (patientId == null || !seenPatients.add(patientId)) {
                continue;
            }
            visible.add(encounter);
        }
        // 批量查名（COM-04）+ 批量病历计数/最新一篇，避免逐患者 Feign 与逐患者两条 SQL。
        Map<Long, String> patientNames = batchPatientNames(visible);
        Map<Long, PatientRecordSummary> recordSummaries = recordSummaries(visible);
        // 病区名/床号批量解析供展示，助手与前端不再直显 wardId/bedId 雪花编号。
        Map<Long, String> wardNames = batchWardNames(visible);
        Map<Long, String> bedNos = batchBedNos(visible);
        List<EmrPatientBox> boxes = new ArrayList<>();
        for (InpatientEncounterEntity encounter : visible) {
            boxes.add(toPatientBox(encounter,
                    patientNames.get(encounter.getPatientId()),
                    recordSummaries.get(encounter.getPatientId()),
                    wardNames.get(encounter.getWardId()),
                    bedNos.get(encounter.getBedId())));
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
            List<InpatientEncounterEntity> relatedEncounters = encounterRepository.selectList(
                    new LambdaQueryWrapper<InpatientEncounterEntity>()
                            .eq(InpatientEncounterEntity::getPatientId, pid));
            boolean accessible = relatedEncounters.stream()
                    .anyMatch(encounter -> canAccessEncounter(actor, encounter));
            if (!accessible) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权查看该患者病历时间轴");
            }
        }

        List<InpatientEncounterEntity> encounters = encounterRepository.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getPatientId, pid)
                        .orderByDesc(InpatientEncounterEntity::getAdmissionTime)
                        .orderByDesc(InpatientEncounterEntity::getId));
        List<EmrRecordEntity> records = new ArrayList<>(emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, pid)
                .ne(EmrRecordEntity::getStatus, EmrRules.VOID)));
        // 病历书从左到右最新→最旧，与所有病历列表共用 EmrRecordOrdering。
        EmrRecordOrdering.sort(records);
        Map<Long, List<EmrConflictEntity>> unresolvedByRecord = unresolvedConflictsByRecord(records);
        // 病历书时间轴批量取最新版本与质控提醒，避免逐病历查版本/归档的 N+1。
        Map<Long, EmrVersion> latestByRecord = latestVersions(records);
        Set<Long> noticeRecordIds = noticeRecordIds(records);
        List<EmrTimelineItem> items = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            EmrVersion version = latestByRecord.get(record.getId());
            List<EmrSection> sections = version == null ? List.of() : version.sections();
            List<EmrConflictEntity> conflicts = unresolvedByRecord.getOrDefault(record.getId(), List.of());
            items.add(new EmrTimelineItem(
                    EmrViews.record(record, noticeRecordIds.contains(record.getId())),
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

    private record PatientRecordSummary(int count, EmrRecordEntity latest) {
    }

    /**
     * 批量查名：优先 COM-04 batchGetBasic 一次取全部患者姓名；整批失败（如个别患者
     * 越权整批拒绝）时逐个按各自访问上下文重试，能解析的照常返回，与 DisplayNameResolver
     * 同口径，避免一人失败拖垮整页姓名。正常路径只有一次 Feign。
     */
    private Map<Long, String> batchPatientNames(List<InpatientEncounterEntity> encounters) {
        Map<Long, String> names = new HashMap<>();
        if (encounters.isEmpty()) {
            return names;
        }
        List<PatientPort.PatientBatchItem> items = encounters.stream()
                .map(encounter -> new PatientPort.PatientBatchItem(
                        EmrRules.text(encounter.getPatientId()), null,
                        EmrRules.text(encounter.getId()), null))
                .toList();
        try {
            List<PatientPort.PatientBasic> basics = patientPort.batchGetBasic(
                    PatientAccessContext.PURPOSE_INPATIENT_RECORD, items);
            if (basics != null) {
                for (PatientPort.PatientBasic basic : basics) {
                    if (basic != null && basic.patientId() != null) {
                        try {
                            names.put(Long.valueOf(basic.patientId().trim()), basic.patientName());
                        } catch (NumberFormatException ignored) {
                            // 非数字患者编号不入表，盒子姓名留空兜底。
                        }
                    }
                }
            }
            if (!names.isEmpty()) {
                return names;
            }
        } catch (RuntimeException ignored) {
            // 落到逐个查询。
        }
        for (InpatientEncounterEntity encounter : encounters) {
            if (names.containsKey(encounter.getPatientId())) {
                continue;
            }
            try {
                PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                        EmrRules.text(encounter.getPatientId()),
                        new PatientAccessContext(
                                PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                                null, EmrRules.text(encounter.getId()), null));
                names.put(encounter.getPatientId(), basic == null ? null : basic.patientName());
            } catch (RuntimeException ignored) {
                names.put(encounter.getPatientId(), null);
            }
        }
        return names;
    }

    /** 一次查询全部可见患者的非作废病历（仅盒子所需列），内存分组计数并取最新一篇。 */
    private Map<Long, PatientRecordSummary> recordSummaries(List<InpatientEncounterEntity> encounters) {
        Map<Long, PatientRecordSummary> summaries = new HashMap<>();
        if (encounters.isEmpty()) {
            return summaries;
        }
        List<Long> patientIds = encounters.stream()
                .map(InpatientEncounterEntity::getPatientId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (patientIds.isEmpty()) {
            return summaries;
        }
        List<EmrRecordEntity> records = emrRecordRepository.selectList(new QueryWrapper<EmrRecordEntity>()
                .select("id", "patient_id", "record_type", "record_date", "record_seq",
                        "title", "status", "emr_category", "created_at")
                .in("patient_id", patientIds)
                .ne("status", EmrRules.VOID));
        Map<Long, List<EmrRecordEntity>> byPatient = new HashMap<>();
        if (records != null) {
            for (EmrRecordEntity record : records) {
                if (record.getPatientId() != null) {
                    byPatient.computeIfAbsent(record.getPatientId(), key -> new ArrayList<>()).add(record);
                }
            }
        }
        for (Map.Entry<Long, List<EmrRecordEntity>> entry : byPatient.entrySet()) {
            List<EmrRecordEntity> rows = entry.getValue();
            // 患者盒子「最新病历」与病历书首篇一致：同日出院小结优先于补记的入院记录。
            EmrRecordOrdering.sort(rows);
            summaries.put(entry.getKey(),
                    new PatientRecordSummary(rows.size(), rows.isEmpty() ? null : rows.get(0)));
        }
        return summaries;
    }

    private Map<Long, String> batchWardNames(List<InpatientEncounterEntity> encounters) {
        List<Long> wardIds = encounters.stream().map(InpatientEncounterEntity::getWardId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> names = new HashMap<>();
        if (!wardIds.isEmpty()) {
            for (WardEntity ward : wardRepository.selectBatchIds(wardIds)) {
                if (ward.getId() != null && ward.getWardName() != null) {
                    names.put(ward.getId(), ward.getWardCode() == null
                            ? ward.getWardName() : ward.getWardCode() + " " + ward.getWardName());
                }
            }
        }
        return names;
    }

    private Map<Long, String> batchBedNos(List<InpatientEncounterEntity> encounters) {
        List<Long> bedIds = encounters.stream().map(InpatientEncounterEntity::getBedId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> bedNos = new HashMap<>();
        if (bedRepository != null && !bedIds.isEmpty()) {
            for (BedEntity bed : bedRepository.selectBatchIds(bedIds)) {
                if (bed.getId() != null && bed.getBedNo() != null) {
                    bedNos.put(bed.getId(), bed.getBedNo() + " 床");
                }
            }
        }
        return bedNos;
    }

    private EmrPatientBox toPatientBox(
            InpatientEncounterEntity encounter,
            String patientName,
            PatientRecordSummary summary,
            String wardName,
            String bedNo
    ) {
        String patientId = EmrRules.text(encounter.getPatientId());
        String encounterId = EmrRules.text(encounter.getId());
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                null,
                encounterId,
                null);
        // 过敏状态无批量接口（PatientPort 只有单查，且 UNKNOWN/失败语义须逐人保留），仍逐人查。
        String allergyStatus = null;
        try {
            PatientPort.AllergyProfile profile = patientPort.getAllergies(patientId, access);
            allergyStatus = profile == null ? null : profile.allergyStatus();
        } catch (RuntimeException ignored) {
            allergyStatus = null;
        }
        EmrRecordEntity latest = summary == null ? null : summary.latest();
        return new EmrPatientBox(
                patientId,
                patientName,
                encounterId,
                encounter.getInpatientNo(),
                EmrRules.text(encounter.getWardId()),
                EmrRules.text(encounter.getBedId()),
                wardName,
                bedNo,
                encounter.getAdmissionDiagnosisName(),
                encounter.getAdmissionTime() == null
                        ? null : encounter.getAdmissionTime().atOffset(ZoneOffset.UTC),
                encounter.getStatus(),
                allergyStatus,
                summary == null ? 0 : summary.count(),
                latest == null ? null : latest.getRecordDate(),
                latest == null ? null : latest.getTitle(),
                latest == null ? null : latest.getStatus(),
                latest == null ? null : latest.getEmrCategory());
    }

    /** 批量取每份病历的最新版本：先按 currentVersionId 批量查，缺失/不一致者再按 recordId 批量补查最高版本号。 */
    private Map<Long, EmrVersion> latestVersions(List<EmrRecordEntity> records) {
        Map<Long, EmrVersion> result = new HashMap<>();
        if (records.isEmpty()) {
            return result;
        }
        List<Long> currentVersionIds = records.stream()
                .map(EmrRecordEntity::getCurrentVersionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, EmrRecordVersionEntity> versionById = new HashMap<>();
        if (!currentVersionIds.isEmpty()) {
            for (EmrRecordVersionEntity version : versionMapper.selectBatchIds(currentVersionIds)) {
                if (version.getId() != null) {
                    versionById.put(version.getId(), version);
                }
            }
        }
        List<Long> missingRecordIds = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            EmrRecordVersionEntity entity = record.getCurrentVersionId() == null
                    ? null : versionById.get(record.getCurrentVersionId());
            if (entity != null && Objects.equals(entity.getRecordId(), record.getId())) {
                result.put(record.getId(), EmrViews.version(objectMapper, entity));
            } else if (record.getId() != null) {
                missingRecordIds.add(record.getId());
            }
        }
        if (!missingRecordIds.isEmpty()) {
            List<EmrRecordVersionEntity> versions = versionMapper.selectList(
                    new LambdaQueryWrapper<EmrRecordVersionEntity>()
                            .in(EmrRecordVersionEntity::getRecordId, missingRecordIds)
                            .orderByDesc(EmrRecordVersionEntity::getVersionNo)
                            .orderByDesc(EmrRecordVersionEntity::getId));
            if (versions != null) {
                for (EmrRecordVersionEntity version : versions) {
                    if (version.getRecordId() != null && !result.containsKey(version.getRecordId())) {
                        result.put(version.getRecordId(), EmrViews.version(objectMapper, version));
                    }
                }
            }
        }
        return result;
    }

    /** 批量判定质控退回提醒：reviewStage=RETURNED_QC 或存在 qcRevisionNotice 归档。 */
    private Set<Long> noticeRecordIds(List<EmrRecordEntity> records) {
        Set<Long> result = new LinkedHashSet<>();
        List<Long> recordIds = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            if (record.getId() == null) {
                continue;
            }
            recordIds.add(record.getId());
            if (EmrRules.RETURNED_QC.equals(record.getReviewStage())) {
                result.add(record.getId());
            }
        }
        if (!recordIds.isEmpty()) {
            List<EmrArchiveEntity> archives = archiveMapper.selectList(
                    new LambdaQueryWrapper<EmrArchiveEntity>()
                            .select(EmrArchiveEntity::getRecordId)
                            .in(EmrArchiveEntity::getRecordId, recordIds)
                            .eq(EmrArchiveEntity::getQcRevisionNotice, 1));
            if (archives != null) {
                for (EmrArchiveEntity archive : archives) {
                    if (archive.getRecordId() != null) {
                        result.add(archive.getRecordId());
                    }
                }
            }
        }
        return result;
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
        Long encounterCount = encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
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
            Long departmentCount = encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                    .eq(InpatientEncounterEntity::getPatientId, patientId)
                    .in(InpatientEncounterEntity::getStatus, List.of("IN_HOSPITAL", "PENDING_DISCHARGE"))
                    .in(InpatientEncounterEntity::getAdmittingDepartmentId, departmentIds));
            if (departmentCount != null && departmentCount > 0) {
                return true;
            }
        }
        Long recordCount = emrRecordRepository.selectCount(new LambdaQueryWrapper<EmrRecordEntity>()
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

    /** 指派给本人的护理任务所属住院记录集合（一次查询，患者列表/时间轴共用）。 */
    private java.util.Set<Long> assignedEncounterIds(Long nurseId) {
        if (nurseId == null || taskMapper == null) {
            return java.util.Set.of();
        }
        java.util.Set<Long> ids = new LinkedHashSet<>();
        taskMapper.selectList(new LambdaQueryWrapper<
                        com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity>()
                        .eq(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getAssignedNurseId,
                                nurseId)
                        .select(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getEncounterId))
                .forEach(task -> {
                    if (task.getEncounterId() != null) {
                        ids.add(task.getEncounterId());
                    }
                });
        return ids;
    }

    private boolean canAccessEncounter(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        Long nurseId = ClinicalAccess.resolveNurseId(actor, staffPort);
        return canAccessEncounter(actor, encounter, new HashMap<>(), nurseId,
                assignedEncounterIds(nurseId));
    }

    /**
     * 非医生患者范围：授权病区（数字 ID 或编码）命中、护士病区级读本地 ACTIVE 病区、
     * 责任护士或指派任务护士任一放行；其余跨病区拒绝，不放大到全院。
     */
    private boolean canAccessEncounter(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            Map<Long, Boolean> wardAccessCache,
            Long nurseId,
            java.util.Set<Long> assignedEncounterIds
    ) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if (encounter == null) {
            return false;
        }
        // 责任护士回落：wardIds 未下发/科室未对齐时，责任患者仍进患者列表与时间轴
        // （连带 AI 患者列表不再恒空）；指派任务患者同理。
        if (nurseId != null && nurseId.equals(encounter.getPrimaryNurseId())) {
            return true;
        }
        if (encounter.getId() != null && assignedEncounterIds != null
                && assignedEncounterIds.contains(encounter.getId())) {
            return true;
        }
        if (encounter.getWardId() == null) {
            return false;
        }
        Long wardId = encounter.getWardId();
        return wardAccessCache.computeIfAbsent(wardId, id -> {
            if (actor.canAccessWard(Long.toString(id))) {
                return true;
            }
            WardEntity ward = wardRepository.selectById(id);
            if (ward == null) {
                return false;
            }
            // 护士 wardIds 未下发：病区级读本地 ACTIVE 病区，患者列表覆盖全病区
            return actor.canAccessWard(ward.getWardCode())
                    || ClinicalAccess.canReadLocalWard(actor, ward.getStatus());
        });
    }

    public EmrRecord get(String recordId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        flush();
        EmrRecordEntity record = requireRecord(EmrRules.parseId(recordId, "病历编号"));
        assertRecordRead(actor, record);
        return EmrViews.record(record, notice(record));
    }

    public List<EmrVersion> versions(String recordId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long id = EmrRules.parseId(recordId, "病历编号");
        flush();
        EmrRecordEntity record = requireRecord(id);
        assertRecordRead(actor, record);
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
        assertRecordRead(actor, record);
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
        assertRecordRead(actor, record);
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
        assertRecordRead(actor, record);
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
        assertRecordRead(actor, record);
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
        Page<EmrRecordEntity> result = emrRecordRepository.selectPage(new Page<>(page, size), query);
        Set<Long> noticeIds = noticeRecordIds(result.getRecords());
        List<EmrRecord> items = result.getRecords().stream()
                .map(record -> EmrViews.record(record, noticeIds.contains(record.getId())))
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
        EmrRecordEntity entity = emrRecordRepository.selectById(id);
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

    /** 住院病历读范围：病区/科室/责任范围，管理员与质控跨病区放行（与费用模块口径一致）。 */
    private void assertEncounterRead(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        String wardCode = null;
        if (encounter.getWardId() != null
                && !actor.canAccessWard(Long.toString(encounter.getWardId()))) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertEncounterRead(actor, encounter, wardCode, staffPort, "无权查看该患者的住院病历");
    }

    /** 病历正文/版本读范围：住院按病区/责任范围，门诊按作者/签名人+科室+挂号归属。 */
    private void assertRecordRead(AuthenticatedActor actor, EmrRecordEntity record) {
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        if (ClinicalAccess.outpatient(record)) {
            if (outpatientPort != null) {
                ClinicalAccess.assertOutpatientRecordRead(actor, record, staffPort, outpatientPort);
                return;
            }
            // 无门诊端口的兼容构造：管理员/质控放行，其余须为作者/签名人或同科室医生。
            if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
                return;
            }
            Long doctorId = ClinicalAccess.resolveDoctorId(actor, staffPort);
            boolean party = doctorId != null && (doctorId.equals(record.getAuthorDoctorId())
                    || doctorId.equals(record.getSignedBy()));
            boolean sameDepartment = record.getDepartmentId() != null && actor.departmentId() != null
                    && Long.toString(record.getDepartmentId()).equals(actor.departmentId().trim());
            if (!party && !(sameDepartment && isDoctorRole(actor))) {
                throw new DomainExceptions.AccessDeniedForResourceException("无权查看该门诊病历");
            }
            return;
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(record.getEncounterId());
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        assertEncounterRead(actor, encounter);
    }

    /** 门诊病历列表读范围：管理员/质控放行；接诊医生本人或同科室医生放行；其余拒绝。 */
    private void assertOutpatientListRead(AuthenticatedActor actor, long registrationId) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if (!isDoctorRole(actor)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权查看该门诊病历");
        }
        if (outpatientPort == null) {
            return;
        }
        OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                EmrRules.text(registrationId), null);
        if (summary == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        Long doctorId = ClinicalAccess.resolveDoctorId(actor, staffPort);
        boolean ownRegistration = doctorId != null && summary.doctorId() != null
                && Long.toString(doctorId).equals(summary.doctorId().trim());
        boolean sameDepartment = summary.departmentId() != null && actor.departmentId() != null
                && summary.departmentId().trim().equals(actor.departmentId().trim());
        if (!ownRegistration && !sameDepartment) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权查看该门诊病历");
        }
    }

    private void flush() {
        sqlSession.clearCache();
    }
}
