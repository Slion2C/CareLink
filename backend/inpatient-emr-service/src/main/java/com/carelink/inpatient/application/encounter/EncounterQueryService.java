package com.carelink.inpatient.application.encounter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterModels.InpatientSummary;
import com.carelink.inpatient.application.encounter.EncounterModels.TimelineEvent;
import com.carelink.inpatient.application.order.OrderQueryService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.application.common.PageResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class EncounterQueryService {

    static final Set<String> STATUSES = Set.of(
            "PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE", "DISCHARGED", "CANCELLED");

    private final InpatientEncounterRepository encounterRepository;
    private final InpatientApplicationMapper applicationMapper;
    private final BedAssignmentMapper assignmentMapper;
    private final DoctorAssignmentMapper doctorMapper;
    private final BedRepository bedRepository;
    private final DisplayNameResolver displayNames;
    private final WardRepository wardRepository;
    private final StaffPort staffPort;
    // summary 汇总与时间线临床/财务事件的只读来源；兼容构造下为 null，对应域跳过不报错。
    private final OrderQueryService orderQueryService;
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final EmrRecordMapper emrRecordMapper;
    private final EmrRecordVersionMapper emrVersionMapper;
    private final EmrArchiveMapper emrArchiveMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final InpatientDischargeMapper dischargeMapper;
    private final ObjectMapper objectMapper;
    private com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper taskMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTaskMapper(
            com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper taskMapper) {
        this.taskMapper = taskMapper;
    }

    @Autowired
    public EncounterQueryService(
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            BedRepository bedRepository,
            DisplayNameResolver displayNames,
            WardRepository wardRepository,
            StaffPort staffPort,
            OrderQueryService orderQueryService,
            InpatientOrderMapper orderMapper,
            OrderItemMapper orderItemMapper,
            EmrRecordMapper emrRecordMapper,
            EmrRecordVersionMapper emrVersionMapper,
            EmrArchiveMapper emrArchiveMapper,
            InpatientChargeItemMapper chargeMapper,
            InpatientDischargeMapper dischargeMapper,
            ObjectMapper objectMapper
    ) {
        this.encounterRepository = encounterRepository;
        this.applicationMapper = applicationMapper;
        this.assignmentMapper = assignmentMapper;
        this.doctorMapper = doctorMapper;
        this.bedRepository = bedRepository;
        this.displayNames = displayNames;
        this.wardRepository = wardRepository;
        this.staffPort = staffPort;
        this.orderQueryService = orderQueryService;
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.emrRecordMapper = emrRecordMapper;
        this.emrVersionMapper = emrVersionMapper;
        this.emrArchiveMapper = emrArchiveMapper;
        this.chargeMapper = chargeMapper;
        this.dischargeMapper = dischargeMapper;
        this.objectMapper = objectMapper;
    }

    /** 兼容既有构造：无临床/财务来源时 summary 对应域为空、时间线只含入院/床位/医生事件。 */
    public EncounterQueryService(
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            BedRepository bedRepository,
            DisplayNameResolver displayNames,
            WardRepository wardRepository,
            StaffPort staffPort
    ) {
        this(encounterRepository, applicationMapper, assignmentMapper, doctorMapper, bedRepository,
                displayNames, wardRepository, staffPort,
                null, null, null, null, null, null, null, null, null);
    }

    /** 兼容既有构造：无病区/员工端口时住院读范围只按科室与数字病区编号判。 */
    public EncounterQueryService(
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            BedRepository bedRepository,
            DisplayNameResolver displayNames
    ) {
        this(encounterRepository, applicationMapper, assignmentMapper, doctorMapper, bedRepository,
                displayNames, null, null);
    }

    /** 兼容既有单元测试直接构造：无姓名解析器时展示姓名为空，前端以编号副行兜底。 */
    public EncounterQueryService(
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            BedRepository bedRepository
    ) {
        this.encounterRepository = encounterRepository;
        this.applicationMapper = applicationMapper;
        this.assignmentMapper = assignmentMapper;
        this.doctorMapper = doctorMapper;
        this.bedRepository = bedRepository;
        this.displayNames = null;
        this.wardRepository = null;
        this.staffPort = null;
        this.orderQueryService = null;
        this.orderMapper = null;
        this.orderItemMapper = null;
        this.emrRecordMapper = null;
        this.emrVersionMapper = null;
        this.emrArchiveMapper = null;
        this.chargeMapper = null;
        this.dischargeMapper = null;
        this.objectMapper = null;
    }

    public PageResult<Encounter> list(
            String status,
            String wardId,
            String departmentId,
            String attendingDoctorId,
            String keyword,
            int page,
            int size
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        requirePage(page, size);
        String normalizedStatus = normalizeStatus(status);
        Long ward = optionalId(wardId, "病区编号");
        Long department = optionalId(departmentId, "科室编号");
        Long doctor = optionalId(attendingDoctorId, "责任医生编号");
        LambdaQueryWrapper<InpatientEncounterEntity> query = new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(normalizedStatus != null, InpatientEncounterEntity::getStatus, normalizedStatus)
                .eq(ward != null, InpatientEncounterEntity::getWardId, ward)
                .eq(department != null, InpatientEncounterEntity::getAdmittingDepartmentId, department)
                .eq(doctor != null, InpatientEncounterEntity::getAttendingDoctorId, doctor);
        applyReadScope(query, actor);
        if (keyword != null && !keyword.isBlank()) {
            String pattern = likePattern(keyword);
            query.and(nested -> nested
                    .apply("inpatient_no LIKE {0} ESCAPE '!'", pattern)
                    .or()
                    .apply("admission_diagnosis_name LIKE {0} ESCAPE '!'", pattern));
        }
        // DB 分页（不再全量载入内存排序截页）：床位序（床号自然序排序键
        // bed.bed_no_sort_key，2 床在 10 床前）为主排序，无床沉底按入院最久在前，
        // 与 patientOrder 口径一致；排序键缺失的存量床回退床号字符串序。
        query.last("ORDER BY "
                + "(CASE WHEN (SELECT b.bed_no_sort_key FROM bed b WHERE b.id = inpatient_encounter.bed_id) IS NULL"
                + " AND (SELECT NULLIF(TRIM(b.bed_no), '') FROM bed b WHERE b.id = inpatient_encounter.bed_id) IS NULL THEN 1 ELSE 0 END), "
                + "COALESCE((SELECT b.bed_no_sort_key FROM bed b WHERE b.id = inpatient_encounter.bed_id),"
                + " (SELECT NULLIF(TRIM(b.bed_no), '') FROM bed b WHERE b.id = inpatient_encounter.bed_id)), "
                + "(SELECT NULLIF(TRIM(b.bed_no), '') FROM bed b WHERE b.id = inpatient_encounter.bed_id), "
                + "(CASE WHEN ward_id IS NULL THEN 1 ELSE 0 END), ward_id, "
                + "(CASE WHEN room_id IS NULL THEN 1 ELSE 0 END), room_id, "
                + "(CASE WHEN admission_time IS NULL THEN 1 ELSE 0 END), admission_time, "
                + "(CASE WHEN created_at IS NULL THEN 1 ELSE 0 END), created_at, id");
        Page<InpatientEncounterEntity> result = encounterRepository.selectPage(new Page<>(page, size), query);
        List<Encounter> items = enrich(result.getRecords());
        return PageResult.of(items, page, size, result.getTotal());
    }

    /** 批量取床号（bedId → bedNo）；无床位/床号为空者不入表，排序时按无床位兜底。 */
    private Map<Long, String> bedNosOf(List<InpatientEncounterEntity> encounters) {
        List<Long> bedIds = encounters.stream()
                .map(InpatientEncounterEntity::getBedId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, String> bedNos = new HashMap<>();
        if (!bedIds.isEmpty()) {
            for (BedEntity bed : bedRepository.selectBatchIds(bedIds)) {
                if (bed.getId() != null && bed.getBedNo() != null && !bed.getBedNo().isBlank()) {
                    bedNos.put(bed.getId(), bed.getBedNo().trim());
                }
            }
        }
        return bedNos;
    }

    /**
     * 患者列表统一排序：有床位者在前、床号自然序升序；无床位者（未分床/床号缺失）沉底，
     * 组内按入院时间升序（入院最久在前）→ 创建时间升序 → 编号升序兜底。
     * 同床号再按病区、病房、入院时间、创建时间、编号稳定排序。
     */
    static Comparator<InpatientEncounterEntity> patientOrder(Map<Long, String> bedNos) {
        return Comparator
                .comparingInt((InpatientEncounterEntity encounter) ->
                        bedNos.containsKey(encounter.getBedId()) ? 0 : 1)
                .thenComparing(encounter -> bedNos.get(encounter.getBedId()),
                        Comparator.nullsLast(EncounterQueryService::compareNatural))
                .thenComparing(InpatientEncounterEntity::getWardId,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(InpatientEncounterEntity::getRoomId,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(InpatientEncounterEntity::getAdmissionTime,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(InpatientEncounterEntity::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(InpatientEncounterEntity::getId,
                        Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /** 自然序比较：委托共享实现 {@link com.carelink.inpatient.application.common.NaturalOrder}。 */
    static int compareNatural(String left, String right) {
        return com.carelink.inpatient.application.common.NaturalOrder.compare(left, right);
    }

    public Encounter get(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientEncounterEntity encounter = requireEncounter(requiredId(encounterId, "住院记录编号"));
        assertEncounterRead(actor, encounter);
        return enrich(List.of(encounter)).get(0);
    }

    /** 批量补展示姓名（患者/责任医生/住院医师/责任护士）；解析失败保留 null，不阻断查询。 */
    private List<Encounter> enrich(List<InpatientEncounterEntity> rows) {
        if (displayNames == null || rows.isEmpty()) {
            return rows.stream().map(EncounterModels::toEncounter).toList();
        }
        Map<String, String> patients = displayNames.patientNames(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                rows.stream().map(row -> new PatientPort.PatientBatchItem(
                        EncounterModels.text(row.getPatientId()), null,
                        EncounterModels.text(row.getId()), null)).toList());
        List<String> doctorIds = new ArrayList<>();
        rows.forEach(row -> {
            doctorIds.add(EncounterModels.text(row.getAttendingDoctorId()));
            doctorIds.add(EncounterModels.text(row.getResidentDoctorId()));
        });
        Map<String, String> doctors = displayNames.doctorNames(doctorIds);
        Map<String, String> nurses = displayNames.nurseNames(rows.stream()
                .map(row -> EncounterModels.text(row.getPrimaryNurseId())).toList());
        return rows.stream().map(row -> EncounterModels.toEncounter(row).withDisplayNames(
                patients.get(EncounterModels.text(row.getPatientId())),
                doctors.get(EncounterModels.text(row.getAttendingDoctorId())),
                doctors.get(EncounterModels.text(row.getResidentDoctorId())),
                nurses.get(EncounterModels.text(row.getPrimaryNurseId())))).toList();
    }

    public List<BedAssignment> bedAssignments(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long id = requiredId(encounterId, "住院记录编号");
        assertEncounterRead(actor, requireEncounter(id));
        List<BedAssignmentEntity> rows = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, id)
                .orderByDesc(BedAssignmentEntity::getCreatedAt)
                .orderByDesc(BedAssignmentEntity::getId));
        return rows.stream().map(EncounterQueryService::toAssignment).toList();
    }

    public PageResult<TimelineEvent> timeline(
            String encounterId,
            String from,
            String to,
            String eventType,
            int page,
            int size
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        requirePage(page, size);
        long id = requiredId(encounterId, "住院记录编号");
        InpatientEncounterEntity encounter = requireEncounter(id);
        // 数据范围断言与 get/bedAssignments 一致：病区/科室/责任人，ADMIN/QC 放行；
        // OpenShare summary 已先做病区断言，内部调用不受影响。
        assertEncounterRead(actor, encounter);
        OffsetDateTime fromTime = parseTime(from, "开始时间");
        OffsetDateTime toTime = parseTime(to, "结束时间");
        String type = eventType == null || eventType.isBlank() ? null : eventType.trim();
        List<TimelineEvent> matched = new ArrayList<>();
        for (TimelineEvent event : collectEvents(encounter)) {
            if (type != null && !type.equals(event.eventType())) {
                continue;
            }
            if (fromTime != null && event.occurredAt().isBefore(fromTime)) {
                continue;
            }
            if (toTime != null && event.occurredAt().isAfter(toTime)) {
                continue;
            }
            matched.add(event);
        }
        matched.sort(Comparator.comparing(TimelineEvent::occurredAt).reversed()
                .thenComparing(TimelineEvent::eventId, Comparator.reverseOrder()));
        int fromIndex = (page - 1) * size;
        List<TimelineEvent> pageItems = fromIndex >= matched.size()
                ? List.of()
                : List.copyOf(matched.subList(fromIndex, Math.min(fromIndex + size, matched.size())));
        return PageResult.of(pageItems, page, size, matched.size());
    }

    public InpatientSummary summary(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        Encounter encounter = get(encounterId);
        long id = requiredId(encounterId, "住院记录编号");
        List<String> diagnosis = encounter.admissionDiagnosisName() == null || encounter.admissionDiagnosisName().isBlank()
                ? List.of()
                : List.of(encounter.admissionDiagnosisName());
        // 汇总各域真实数据（此前 dischargeDiagnosis/orders/emrRecords/sourceManifest 恒空）：
        // 医嘱走 OrderQueryService（同住院读范围断言），病历只露元数据不出正文。
        var orderPage = orderQueryService == null
                ? null
                : orderQueryService.list(encounterId, null, null, 1, 100);
        List<Object> orders = orderPage == null ? List.of() : new ArrayList<>(orderPage.items());
        long orderTotal = orderPage == null ? 0 : orderPage.total();
        List<EmrRecordEntity> emrRows = emrRows(id);
        Set<Long> qcRecordIds = qcRecordIds(emrRows);
        List<Object> emrRecords = new ArrayList<>();
        for (EmrRecordEntity row : emrRows) {
            emrRecords.add(toEmrRecord(row, qcRecordIds.contains(row.getId())
                    || "RETURNED_QC".equals(row.getReviewStage())));
        }
        boolean qcNotice = emrRecords.stream()
                .anyMatch(row -> ((EmrRecord) row).qcRevisionNotice());
        List<InpatientChargeItemEntity> charges = chargeRows(id);
        List<InpatientDischargeEntity> discharges = dischargeRows(id);
        List<TimelineEvent> recent = timeline(encounterId, null, null, null, 1, 20).items();
        return new InpatientSummary(
                encounter.encounterId(),
                encounter.inpatientNo(),
                encounter.patientId(),
                encounter.status(),
                encounter.admissionTime(),
                encounter.dischargeTime(),
                diagnosis,
                dischargeDiagnosis(emrRows),
                orders,
                emrRecords,
                recent,
                OffsetDateTime.now(ZoneOffset.UTC),
                actor.userId(),
                qcNotice,
                sourceManifest(orderTotal, emrRows.size(),
                        emrRows.isEmpty() ? null : emrRows.get(0).getCreatedAt(), charges, discharges)
        );
    }

    /** 对外 summary 复用：调用方已做病区/范围断言，此处只读汇总出院诊断。 */
    public List<String> dischargeDiagnosisOf(long encounterId) {
        return dischargeDiagnosis(emrRows(encounterId));
    }

    /** 对外 summary 复用：来源清单（医嘱/病历计数由调用方按其可见范围传入）。 */
    public List<Object> sourceManifestOf(long encounterId, long orderCount, int emrCount) {
        return sourceManifest(orderCount, emrCount, null, chargeRows(encounterId), dischargeRows(encounterId));
    }

    private List<EmrRecordEntity> emrRows(long encounterId) {
        if (emrRecordMapper == null) {
            return List.of();
        }
        List<EmrRecordEntity> rows = emrRecordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getEncounterId, encounterId)
                .orderByDesc(EmrRecordEntity::getCreatedAt)
                .orderByDesc(EmrRecordEntity::getId));
        return rows == null ? List.of() : rows;
    }

    private List<InpatientChargeItemEntity> chargeRows(long encounterId) {
        if (chargeMapper == null) {
            return List.of();
        }
        List<InpatientChargeItemEntity> rows = chargeMapper.selectList(
                new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getEncounterId, encounterId)
                        .orderByAsc(InpatientChargeItemEntity::getCreatedAt)
                        .orderByAsc(InpatientChargeItemEntity::getId));
        return rows == null ? List.of() : rows;
    }

    private List<InpatientDischargeEntity> dischargeRows(long encounterId) {
        if (dischargeMapper == null) {
            return List.of();
        }
        List<InpatientDischargeEntity> rows = dischargeMapper.selectList(
                new LambdaQueryWrapper<InpatientDischargeEntity>()
                        .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                        .orderByAsc(InpatientDischargeEntity::getCreatedAt)
                        .orderByAsc(InpatientDischargeEntity::getId));
        return rows == null ? List.of() : rows;
    }

    /** 质控修订提醒：存在 qcRevisionNotice 归档的病历（与对外 summary 口径一致）。 */
    private Set<Long> qcRecordIds(List<EmrRecordEntity> emrRows) {
        if (emrArchiveMapper == null || emrRows.isEmpty()) {
            return Set.of();
        }
        List<Long> recordIds = emrRows.stream().map(EmrRecordEntity::getId)
                .filter(Objects::nonNull).toList();
        if (recordIds.isEmpty()) {
            return Set.of();
        }
        List<EmrArchiveEntity> archives = emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .in(EmrArchiveEntity::getRecordId, recordIds)
                .eq(EmrArchiveEntity::getQcRevisionNotice, 1));
        if (archives == null) {
            return Set.of();
        }
        return archives.stream().map(EmrArchiveEntity::getRecordId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
    }

    private static EmrRecord toEmrRecord(EmrRecordEntity row, boolean qcRevisionNotice) {
        return new EmrRecord(
                EncounterModels.text(row.getId()),
                row.getRecordNo(),
                row.getEmrCategory(),
                EncounterModels.text(row.getEncounterId()),
                EncounterModels.text(row.getRegistrationId()),
                EncounterModels.text(row.getPatientId()),
                row.getRecordType(),
                row.getTitle(),
                row.getRecordDate(),
                row.getRecordSeq(),
                EncounterModels.text(row.getTemplateId()),
                row.getTemplateVersion(),
                EncounterModels.text(row.getAuthorDoctorId()),
                EncounterModels.text(row.getDepartmentId()),
                row.getStatus(),
                row.getReviewStage(),
                row.getDueRule(),
                EncounterModels.utc(row.getDueAt()),
                row.getQcStatus(),
                row.getQcReturnReason(),
                qcRevisionNotice,
                EncounterModels.text(row.getCurrentVersionId()),
                row.getCreationSource(),
                EncounterModels.utc(row.getSignedAt()),
                EncounterModels.text(row.getSignedBy()),
                EncounterModels.utc(row.getArchivedAt()),
                row.getVersion(),
                EncounterModels.utc(row.getCreatedAt())
        );
    }

    /** 出院诊断取最新出院小结（recordType=DISCHARGE）当前版本的出院诊断章节，无小结则为空。 */
    private List<String> dischargeDiagnosis(List<EmrRecordEntity> emrRows) {
        if (emrVersionMapper == null) {
            return List.of();
        }
        EmrRecordEntity dischargeRecord = null;
        for (EmrRecordEntity row : emrRows) {
            if ("DISCHARGE".equals(row.getRecordType()) && row.getCurrentVersionId() != null) {
                dischargeRecord = row;
                break;
            }
        }
        if (dischargeRecord == null) {
            return List.of();
        }
        EmrRecordVersionEntity version = emrVersionMapper.selectById(dischargeRecord.getCurrentVersionId());
        if (version == null || version.getContentJson() == null || version.getContentJson().isBlank()) {
            return List.of();
        }
        try {
            ObjectMapper mapper = objectMapper == null ? new ObjectMapper() : objectMapper;
            JsonNode sections = mapper.readTree(version.getContentJson()).path("sections");
            if (!sections.isArray()) {
                return List.of();
            }
            for (JsonNode section : sections) {
                String code = section.path("code").asText("");
                String title = section.path("title").asText("");
                if ("dischargeDiagnosis".equals(code)
                        || ("diagnosis".equals(code) && title.contains("出院诊断"))) {
                    String content = section.path("content").asText("").trim();
                    if (content.isBlank()) {
                        return List.of();
                    }
                    return java.util.Arrays.stream(content.split("[；;、\\n]"))
                            .map(String::trim)
                            .filter(text -> !text.isEmpty())
                            .toList();
                }
            }
        } catch (Exception ignored) {
            // 章节 JSON 损坏时出院诊断留空，不阻断 summary 其余汇总。
            return List.of();
        }
        return List.of();
    }

    /** 来源域与版本清单：各域记录数与最新时间，供调用方判断汇总完整度。 */
    private static List<Object> sourceManifest(
            long orderCount,
            int emrCount,
            LocalDateTime emrLatestAt,
            List<InpatientChargeItemEntity> charges,
            List<InpatientDischargeEntity> discharges
    ) {
        List<Object> manifest = new ArrayList<>();
        manifest.add(manifestRow("ENCOUNTER", 1, null));
        manifest.add(manifestRow("ORDER", orderCount, null));
        manifest.add(manifestRow("EMR", emrCount, emrLatestAt));
        manifest.add(manifestRow("CHARGE", charges.size(),
                charges.isEmpty() ? null : charges.get(charges.size() - 1).getCreatedAt()));
        manifest.add(manifestRow("DISCHARGE", discharges.size(),
                discharges.isEmpty() ? null : discharges.get(discharges.size() - 1).getCreatedAt()));
        return manifest;
    }

    private static Map<String, Object> manifestRow(String domain, long count, LocalDateTime latestAt) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("domain", domain);
        row.put("count", count);
        if (latestAt != null) {
            row.put("latestAt", EncounterModels.utc(latestAt).toString());
        }
        return row;
    }

    private List<TimelineEvent> collectEvents(InpatientEncounterEntity encounter) {
        List<TimelineEvent> events = new ArrayList<>();
        InpatientApplicationEntity application = encounter.getApplicationId() == null
                ? null
                : applicationMapper.selectById(encounter.getApplicationId());
        if (application != null && application.getSubmittedAt() != null) {
            events.add(event(
                    "application-submit-" + application.getId(),
                    "ADMISSION",
                    application.getSubmittedAt(),
                    "提交入院申请",
                    application.getApplyNo(),
                    "APPLICATION",
                    application.getId(),
                    application.getApplicantDoctorId() != null
                            ? application.getApplicantDoctorId()
                            : application.getUpdatedBy(),
                    Map.of("status", "SUBMITTED")
            ));
        }
        if (application != null && application.getAcceptedAt() != null) {
            events.add(event(
                    "application-accept-" + application.getId(),
                    "ADMISSION",
                    application.getAcceptedAt(),
                    "接收入院",
                    application.getApplyNo(),
                    "APPLICATION",
                    application.getId(),
                    application.getAcceptedBy(),
                    Map.of("status", "ACCEPTED")
            ));
        }
        if (encounter.getAdmissionTime() != null) {
            events.add(event(
                    "encounter-admit-" + encounter.getId(),
                    "ADMISSION",
                    encounter.getAdmissionTime(),
                    "正式入院",
                    encounter.getInpatientNo(),
                    "ENCOUNTER",
                    encounter.getId(),
                    encounter.getUpdatedBy(),
                    Map.of("status", "IN_HOSPITAL")
            ));
        }
        if ("CANCELLED".equals(encounter.getStatus()) && encounter.getReissueReason() != null) {
            events.add(event(
                    "encounter-reissue-" + encounter.getId(),
                    "ADMISSION",
                    encounter.getUpdatedAt() == null ? encounter.getCreatedAt() : encounter.getUpdatedAt(),
                    "重发住院号",
                    encounter.getReissueReason(),
                    "ENCOUNTER",
                    encounter.getId(),
                    encounter.getUpdatedBy(),
                    Map.of("status", "CANCELLED")
            ));
        } else if ("CANCELLED".equals(encounter.getStatus())) {
            events.add(event(
                    "encounter-cancel-" + encounter.getId(),
                    "ADMISSION",
                    encounter.getUpdatedAt() == null ? encounter.getCreatedAt() : encounter.getUpdatedAt(),
                    "取消住院",
                    encounter.getCloseReason(),
                    "ENCOUNTER",
                    encounter.getId(),
                    encounter.getUpdatedBy(),
                    Map.of("status", "CANCELLED")
            ));
        }
        List<BedAssignmentEntity> beds = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounter.getId()));
        for (BedAssignmentEntity row : beds) {
            events.add(bedEvent(row));
        }
        List<DoctorAssignmentEntity> doctors = doctorMapper.selectList(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, encounter.getId()));
        for (DoctorAssignmentEntity row : doctors) {
            LocalDateTime assignedAt = row.getAssignedAt() == null ? row.getCreatedAt() : row.getAssignedAt();
            events.add(event(
                    "doctor-assign-" + row.getId(),
                    "DOCTOR",
                    assignedAt,
                    "分派医生",
                    row.getRole(),
                    "DOCTOR_ASSIGNMENT",
                    row.getId(),
                    row.getAssignedBy(),
                    Map.of("role", row.getRole() == null ? "" : row.getRole(), "status", "ACTIVE")
            ));
            if (row.getEndedAt() != null) {
                events.add(event(
                        "doctor-end-" + row.getId(),
                        "DOCTOR",
                        row.getEndedAt(),
                        "结束医生分配",
                        row.getRole(),
                        "DOCTOR_ASSIGNMENT",
                        row.getId(),
                        row.getAssignedBy(),
                        Map.of("role", row.getRole() == null ? "" : row.getRole(), "status", "ENDED")
                ));
            }
        }
        // 临床与财务事件（契约 TimelineEvent：ORDER/LAB/EXAM/EMR/SIGN/ARCHIVE/DISCHARGE/CHARGE），
        // 此前时间线只有 ADMISSION/BED/DOCTOR，全病程视图缺临床与费用过程。
        collectOrderEvents(encounter, events);
        collectEmrEvents(encounter, events);
        collectChargeEvents(encounter, events);
        collectDischargeEvents(encounter, events);
        return events;
    }

    private void collectOrderEvents(InpatientEncounterEntity encounter, List<TimelineEvent> events) {
        if (orderMapper == null) {
            return;
        }
        List<InpatientOrderEntity> orders = orderMapper.selectList(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, encounter.getId()));
        if (orders == null || orders.isEmpty()) {
            return;
        }
        Map<Long, InpatientOrderEntity> byId = new HashMap<>();
        for (InpatientOrderEntity order : orders) {
            byId.put(order.getId(), order);
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("status", order.getStatus() == null ? "" : order.getStatus());
            payload.put("orderType", order.getOrderType() == null ? "" : order.getOrderType());
            events.add(event(
                    "order-create-" + order.getId(), "ORDER",
                    firstTime(order.getSubmittedAt(), order.getCreatedAt()),
                    order.getSubmittedAt() == null ? "开立医嘱" : "提交医嘱",
                    order.getOrderNo(), "ORDER", order.getId(), order.getDoctorId(), payload));
            if (order.getVerifiedAt() != null) {
                events.add(event(
                        "order-verify-" + order.getId(), "ORDER", order.getVerifiedAt(),
                        "医嘱校对", order.getOrderNo(), "ORDER", order.getId(),
                        order.getVerifiedBy(), payload));
            }
            if (order.getRejectedAt() != null) {
                events.add(event(
                        "order-reject-" + order.getId(), "ORDER", order.getRejectedAt(),
                        "医嘱驳回", order.getRejectReason(), "ORDER", order.getId(),
                        order.getRejectedBy(), payload));
            }
            if (order.getStopTime() != null) {
                events.add(event(
                        "order-stop-" + order.getId(), "ORDER", order.getStopTime(),
                        "停止医嘱", order.getStopReason(), "ORDER", order.getId(),
                        order.getStoppedBy(), payload));
            }
            if (order.getCancelledAt() != null) {
                events.add(event(
                        "order-cancel-" + order.getId(), "ORDER", order.getCancelledAt(),
                        "取消医嘱", order.getCancelReason(), "ORDER", order.getId(),
                        order.getDoctorId(), payload));
            }
        }
        if (orderItemMapper == null) {
            return;
        }
        List<OrderItemEntity> items = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                .in(OrderItemEntity::getOrderId, byId.keySet())
                .in(OrderItemEntity::getItemType, List.of("LAB", "EXAM")));
        if (items == null) {
            return;
        }
        for (OrderItemEntity item : items) {
            InpatientOrderEntity order = byId.get(item.getOrderId());
            boolean lab = "LAB".equals(item.getItemType());
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("status", item.getStatus() == null ? "" : item.getStatus());
            payload.put("itemType", item.getItemType());
            if (item.getOrderId() != null) {
                payload.put("orderId", Long.toString(item.getOrderId()));
            }
            events.add(event(
                    (lab ? "lab-" : "exam-") + item.getId(),
                    lab ? "LAB" : "EXAM",
                    firstTime(item.getCreatedAt(), order == null ? null : order.getCreatedAt()),
                    lab ? "开立检验" : "开立检查",
                    item.getItemName(), "ORDER_ITEM", item.getId(),
                    order == null ? null : order.getDoctorId(), payload));
        }
    }

    private void collectEmrEvents(InpatientEncounterEntity encounter, List<TimelineEvent> events) {
        List<EmrRecordEntity> rows = emrRows(encounter.getId());
        if (rows.isEmpty()) {
            return;
        }
        Set<Long> archivedRecordIds = new HashSet<>();
        if (emrArchiveMapper != null) {
            List<Long> recordIds = rows.stream().map(EmrRecordEntity::getId)
                    .filter(Objects::nonNull).toList();
            List<EmrArchiveEntity> archives = recordIds.isEmpty() ? List.of()
                    : emrArchiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                            .in(EmrArchiveEntity::getRecordId, recordIds));
            if (archives != null) {
                for (EmrArchiveEntity archive : archives) {
                    archivedRecordIds.add(archive.getRecordId());
                    events.add(event(
                            "emr-archive-" + archive.getId(), "ARCHIVE",
                            firstTime(archive.getArchivedAt(), archive.getCreatedAt()),
                            "病历归档", archive.getArchiveNo(), "EMR_ARCHIVE", archive.getId(),
                            archive.getArchivedBy(),
                            Map.of("status", archive.getStatus() == null ? "" : archive.getStatus(),
                                    "recordId", EncounterModels.text(archive.getRecordId()) == null
                                            ? "" : EncounterModels.text(archive.getRecordId()))));
                }
            }
        }
        for (EmrRecordEntity row : rows) {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("status", row.getStatus() == null ? "" : row.getStatus());
            payload.put("recordType", row.getRecordType() == null ? "" : row.getRecordType());
            events.add(event(
                    "emr-create-" + row.getId(), "EMR", row.getCreatedAt(),
                    "创建病历", row.getTitle(), "EMR_RECORD", row.getId(),
                    row.getAuthorDoctorId(), payload));
            if (row.getSignedAt() != null) {
                events.add(event(
                        "emr-sign-" + row.getId(), "SIGN", row.getSignedAt(),
                        "病历签名", row.getTitle(), "EMR_RECORD", row.getId(),
                        row.getSignedBy(), payload));
            }
            if (row.getArchivedAt() != null && !archivedRecordIds.contains(row.getId())) {
                events.add(event(
                        "emr-archive-record-" + row.getId(), "ARCHIVE", row.getArchivedAt(),
                        "病历归档", row.getTitle(), "EMR_RECORD", row.getId(),
                        row.getSignedBy(), payload));
            }
        }
    }

    private void collectChargeEvents(InpatientEncounterEntity encounter, List<TimelineEvent> events) {
        for (InpatientChargeItemEntity charge : chargeRows(encounter.getId())) {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("status", charge.getStatus() == null ? "" : charge.getStatus());
            payload.put("category", charge.getCategory() == null ? "" : charge.getCategory());
            if (charge.getAmount() != null) {
                payload.put("amount", charge.getAmount().toPlainString());
            }
            String summary = charge.getItemName() == null ? "" : charge.getItemName();
            if (charge.getAmount() != null) {
                summary = summary + " " + charge.getAmount().toPlainString() + "元";
            }
            if (charge.getSubmittedAt() == null && charge.getSettledAt() == null) {
                events.add(event(
                        "charge-create-" + charge.getId(), "CHARGE", charge.getCreatedAt(),
                        "费用记账", summary, "CHARGE_ITEM", charge.getId(),
                        charge.getCreatedBy(), payload));
            }
            if (charge.getSubmittedAt() != null) {
                events.add(event(
                        "charge-submit-" + charge.getId(), "CHARGE", charge.getSubmittedAt(),
                        "费用提交", summary, "CHARGE_ITEM", charge.getId(),
                        charge.getUpdatedBy(), payload));
            }
            if (charge.getSettledAt() != null) {
                events.add(event(
                        "charge-settle-" + charge.getId(), "CHARGE", charge.getSettledAt(),
                        "费用结算", summary, "CHARGE_ITEM", charge.getId(),
                        charge.getUpdatedBy(), payload));
            }
        }
    }

    private void collectDischargeEvents(InpatientEncounterEntity encounter, List<TimelineEvent> events) {
        boolean completed = false;
        for (InpatientDischargeEntity discharge : dischargeRows(encounter.getId())) {
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("status", discharge.getStatus() == null ? "" : discharge.getStatus());
            if (discharge.getDischargeType() != null) {
                payload.put("dischargeType", discharge.getDischargeType());
            }
            if (discharge.getInitiatedAt() != null) {
                events.add(event(
                        "discharge-initiate-" + discharge.getId(), "DISCHARGE",
                        discharge.getInitiatedAt(), "发起出院", discharge.getDischargeNo(),
                        "DISCHARGE", discharge.getId(), discharge.getInitiatedBy(), payload));
            }
            if (discharge.getSettledAt() != null) {
                Map<String, String> settlePayload = new LinkedHashMap<>(payload);
                if (discharge.getSettlementAmount() != null) {
                    settlePayload.put("amount", discharge.getSettlementAmount().toPlainString());
                }
                events.add(event(
                        "discharge-settle-" + discharge.getId(), "CHARGE",
                        discharge.getSettledAt(), "出院结算", discharge.getSettlementNo(),
                        "DISCHARGE", discharge.getId(), discharge.getCompletedBy(), settlePayload));
            }
            if (discharge.getCompletedAt() != null) {
                completed = true;
                events.add(event(
                        "discharge-complete-" + discharge.getId(), "DISCHARGE",
                        discharge.getCompletedAt(), "完成出院", discharge.getDischargeNo(),
                        "DISCHARGE", discharge.getId(), discharge.getCompletedBy(), payload));
            }
            if (discharge.getLastCancelledAt() != null) {
                events.add(event(
                        "discharge-cancel-" + discharge.getId(), "DISCHARGE",
                        discharge.getLastCancelledAt(), "取消出院", discharge.getLastCancelReason(),
                        "DISCHARGE", discharge.getId(), discharge.getLastCancelledBy(), payload));
            }
        }
        if (!completed && encounter.getDischargeTime() != null) {
            events.add(event(
                    "encounter-discharge-" + encounter.getId(), "DISCHARGE",
                    encounter.getDischargeTime(), "出院", encounter.getInpatientNo(),
                    "ENCOUNTER", encounter.getId(), encounter.getUpdatedBy(),
                    Map.of("status", encounter.getStatus() == null ? "" : encounter.getStatus())));
        }
    }

    private static TimelineEvent bedEvent(BedAssignmentEntity row) {
        String title;
        LocalDateTime when;
        if ("RELEASED".equals(row.getStatus())) {
            title = "释放床位";
            when = firstTime(row.getEndedAt(), row.getUpdatedAt(), row.getCreatedAt());
        } else if ("TRANSFER".equals(row.getAssignmentType())) {
            title = "转床";
            when = firstTime(row.getStartedAt(), row.getCreatedAt());
        } else if ("RESERVED".equals(row.getStatus())) {
            title = "预留床位";
            when = firstTime(row.getReservedAt(), row.getCreatedAt());
        } else {
            title = "占用床位";
            when = firstTime(row.getStartedAt(), row.getReservedAt(), row.getCreatedAt());
        }
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("status", row.getStatus() == null ? "" : row.getStatus());
        payload.put("assignmentType", row.getAssignmentType() == null ? "" : row.getAssignmentType());
        if (row.getBedId() != null) {
            payload.put("bedId", Long.toString(row.getBedId()));
        }
        Long actorId = row.getAssignedBy();
        if ("RELEASED".equals(row.getStatus())) {
            actorId = row.getEndedBy() != null ? row.getEndedBy() : row.getAssignedBy();
        }
        return event(
                "bed-" + row.getId() + "-" + row.getStatus(),
                "BED",
                when,
                title,
                row.getReason(),
                "BED_ASSIGNMENT",
                row.getId(),
                actorId,
                payload
        );
    }

    private static TimelineEvent event(
            String eventId,
            String eventType,
            LocalDateTime occurredAt,
            String title,
            String summary,
            String sourceType,
            Long sourceId,
            Long actorId,
            Map<String, String> payload
    ) {
        LocalDateTime when = occurredAt == null ? LocalDateTime.now(ZoneOffset.UTC) : occurredAt;
        return new TimelineEvent(
                eventId,
                eventType,
                EncounterModels.utc(when),
                title,
                summary,
                sourceType,
                EncounterModels.text(sourceId),
                EncounterModels.text(actorId),
                payload
        );
    }

    /** 住院读范围断言：病区/科室/责任范围，管理员与质控跨病区放行（与费用模块口径一致）。 */
    private void assertEncounterRead(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        String wardCode = null;
        if (encounter.getWardId() != null && wardRepository != null
                && !actor.canAccessWard(Long.toString(encounter.getWardId()))) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertEncounterRead(actor, encounter, wardCode, staffPort, "无权查看该住院记录");
    }

    /**
     * 住院列表数据范围过滤（SQL 层）：管理员/质控不限；其余只看本病区（wardIds 数字
     * 编号或病区编码解析出的病区；护士 wardIds 未下发时为本地 ACTIVE 病区病区级读）、
     * 本科室收治、本人责任（主治/住院医师/责任护士）或指派任务患者的住院记录，
     * 跨病区跨科室记录不出现在列表中。
     */
    private void applyReadScope(
            LambdaQueryWrapper<InpatientEncounterEntity> query, AuthenticatedActor actor) {
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        Set<Long> wardIds = actorWardIds(actor);
        if (wardIds.isEmpty() && ClinicalAccess.isNurseWardReader(actor)
                && wardRepository != null) {
            // 护士 wardIds 未下发：住院列表按本地 ACTIVE 病区病区级读放行（床位看板患者加载），
            // 不因登录科室 201 与收治科室 1001 未对齐而恒空；无本地 ACTIVE 病区不放大。
            wardIds = new java.util.LinkedHashSet<>();
            for (WardEntity ward : wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getStatus, "ACTIVE")
                    .select(WardEntity::getId))) {
                if (ward.getId() != null) {
                    wardIds.add(ward.getId());
                }
            }
        }
        Long departmentId = parseLongOrNull(actor.departmentId());
        Long doctorId = ClinicalAccess.resolveDoctorId(actor, staffPort);
        Long nurseId = doctorId == null ? ClinicalAccess.resolveNurseId(actor, staffPort) : null;
        java.util.Set<Long> assignedEncounterIds = java.util.Set.of();
        if (nurseId != null && taskMapper != null) {
            java.util.Set<Long> assigned = new java.util.LinkedHashSet<>();
            taskMapper.selectList(new LambdaQueryWrapper<
                            com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity>()
                            .eq(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getAssignedNurseId,
                                    nurseId)
                            .select(com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity::getEncounterId))
                    .forEach(task -> {
                        if (task.getEncounterId() != null) {
                            assigned.add(task.getEncounterId());
                        }
                    });
            assignedEncounterIds = assigned;
        }
        java.util.Set<Long> assignedScope = assignedEncounterIds;
        java.util.Set<Long> wardScope = wardIds;
        query.and(wrapper -> {
            boolean started = false;
            if (!wardScope.isEmpty()) {
                wrapper.in(InpatientEncounterEntity::getWardId, wardScope);
                started = true;
            }
            if (departmentId != null) {
                if (started) {
                    wrapper.or();
                }
                wrapper.eq(InpatientEncounterEntity::getAdmittingDepartmentId, departmentId);
                started = true;
            }
            if (doctorId != null) {
                if (started) {
                    wrapper.or();
                }
                wrapper.eq(InpatientEncounterEntity::getAttendingDoctorId, doctorId)
                        .or()
                        .eq(InpatientEncounterEntity::getResidentDoctorId, doctorId);
                started = true;
            }
            if (nurseId != null) {
                if (started) {
                    wrapper.or();
                }
                wrapper.eq(InpatientEncounterEntity::getPrimaryNurseId, nurseId);
                started = true;
            }
            if (!assignedScope.isEmpty()) {
                if (started) {
                    wrapper.or();
                }
                wrapper.in(InpatientEncounterEntity::getId, assignedScope);
                started = true;
            }
            if (!started) {
                wrapper.eq(InpatientEncounterEntity::getId, -1L);
            }
        });
    }

    /** actor.wardIds 可能是数字病区 ID 或病区编码（如 W01），统一解析为数字病区 ID 集合。 */
    private Set<Long> actorWardIds(AuthenticatedActor actor) {
        Set<Long> wardIds = new java.util.LinkedHashSet<>();
        List<String> codes = new ArrayList<>();
        for (String wardId : actor.wardIds()) {
            Long numeric = parseLongOrNull(wardId);
            if (numeric != null) {
                wardIds.add(numeric);
            } else if (wardId != null && !wardId.isBlank()) {
                codes.add(wardId.trim());
            }
        }
        if (!codes.isEmpty() && wardRepository != null) {
            for (WardEntity ward : wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                    .in(WardEntity::getWardCode, codes))) {
                if (ward.getId() != null) {
                    wardIds.add(ward.getId());
                }
            }
        }
        return wardIds;
    }

    private static Long parseLongOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity entity = encounterRepository.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return entity;
    }

    private static LocalDateTime firstTime(LocalDateTime... values) {
        for (LocalDateTime value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static void requirePage(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须满足 page>=1 且 1<=size<=100");
        }
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String text = status.trim();
        if (!STATUSES.contains(text)) {
            throw new DomainExceptions.ValidationException("住院状态不在允许范围内");
        }
        return text;
    }

    static long requiredId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    static Long optionalId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return requiredId(raw, label);
    }

    static String likePattern(String keyword) {
        String escaped = keyword.trim()
                .replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
        return "%" + escaped + "%";
    }

    private static OffsetDateTime parseTime(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.trim());
        } catch (DateTimeParseException ignored) {
            try {
                return java.time.Instant.parse(raw.trim()).atOffset(ZoneOffset.UTC);
            } catch (DateTimeParseException ex) {
                throw new DomainExceptions.ValidationException(label + "必须是 ISO-8601 时间");
            }
        }
    }

    private static BedAssignment toAssignment(BedAssignmentEntity entity) {
        return new BedAssignment(
                EncounterModels.text(entity.getId()),
                EncounterModels.text(entity.getEncounterId()),
                EncounterModels.text(entity.getBedId()),
                EncounterModels.text(entity.getWardId()),
                EncounterModels.text(entity.getRoomId()),
                entity.getAssignmentType(),
                entity.getStatus(),
                EncounterModels.text(entity.getRecommendationId()),
                entity.getApprovalLevel(),
                EncounterModels.text(entity.getSecondaryApprovedBy()),
                EncounterModels.utc(entity.getSecondaryApprovedAt()),
                entity.getReason(),
                EncounterModels.text(entity.getAssignedBy()),
                EncounterModels.utc(entity.getReservedAt()),
                EncounterModels.utc(entity.getStartedAt()),
                EncounterModels.utc(entity.getEndedAt())
        );
    }
}
