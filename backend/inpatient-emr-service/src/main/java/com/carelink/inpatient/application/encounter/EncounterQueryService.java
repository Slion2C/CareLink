package com.carelink.inpatient.application.encounter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterModels.InpatientSummary;
import com.carelink.inpatient.application.encounter.EncounterModels.TimelineEvent;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.interfaces.rest.PageResult;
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
import java.util.Objects;
import java.util.Set;

@Service
public class EncounterQueryService {

    static final Set<String> STATUSES = Set.of(
            "PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE", "DISCHARGED", "CANCELLED");

    private final InpatientEncounterMapper encounterMapper;
    private final InpatientApplicationMapper applicationMapper;
    private final BedAssignmentMapper assignmentMapper;
    private final DoctorAssignmentMapper doctorMapper;
    private final BedMapper bedMapper;
    private final DisplayNameResolver displayNames;

    @Autowired
    public EncounterQueryService(
            InpatientEncounterMapper encounterMapper,
            InpatientApplicationMapper applicationMapper,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            BedMapper bedMapper,
            DisplayNameResolver displayNames
    ) {
        this.encounterMapper = encounterMapper;
        this.applicationMapper = applicationMapper;
        this.assignmentMapper = assignmentMapper;
        this.doctorMapper = doctorMapper;
        this.bedMapper = bedMapper;
        this.displayNames = displayNames;
    }

    /** 兼容既有单元测试直接构造：无姓名解析器时展示姓名为空，前端以编号副行兜底。 */
    public EncounterQueryService(
            InpatientEncounterMapper encounterMapper,
            InpatientApplicationMapper applicationMapper,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            BedMapper bedMapper
    ) {
        this.encounterMapper = encounterMapper;
        this.applicationMapper = applicationMapper;
        this.assignmentMapper = assignmentMapper;
        this.doctorMapper = doctorMapper;
        this.bedMapper = bedMapper;
        this.displayNames = null;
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
        ActorContext.requireStaff();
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
        if (keyword != null && !keyword.isBlank()) {
            String pattern = likePattern(keyword);
            query.and(nested -> nested
                    .apply("inpatient_no LIKE {0} ESCAPE '!'", pattern)
                    .or()
                    .apply("admission_diagnosis_name LIKE {0} ESCAPE '!'", pattern));
        }
        // 后端排序为准：床位序（床号自然序，2 床在 10 床前）为主排序，再分页截取；
        // 不再按创建时间倒序把入院最久的患者截掉。各页统一上限时可见集合一致。
        List<InpatientEncounterEntity> matched = new ArrayList<>(encounterMapper.selectList(query));
        matched.sort(patientOrder(bedNosOf(matched)));
        int from = (page - 1) * size;
        List<InpatientEncounterEntity> pageRows = from >= matched.size()
                ? List.of()
                : matched.subList(from, Math.min(from + size, matched.size()));
        List<Encounter> items = enrich(pageRows);
        return PageResult.of(items, page, size, matched.size());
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
            for (BedEntity bed : bedMapper.selectBatchIds(bedIds)) {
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
        ActorContext.requireStaff();
        return enrich(List.of(requireEncounter(requiredId(encounterId, "住院记录编号")))).get(0);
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
        ActorContext.requireStaff();
        long id = requiredId(encounterId, "住院记录编号");
        requireEncounter(id);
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
        ActorContext.requireStaff();
        requirePage(page, size);
        long id = requiredId(encounterId, "住院记录编号");
        InpatientEncounterEntity encounter = requireEncounter(id);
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
        List<String> diagnosis = encounter.admissionDiagnosisName() == null || encounter.admissionDiagnosisName().isBlank()
                ? List.of()
                : List.of(encounter.admissionDiagnosisName());
        List<TimelineEvent> recent = timeline(encounterId, null, null, null, 1, 20).items();
        return new InpatientSummary(
                encounter.encounterId(),
                encounter.inpatientNo(),
                encounter.patientId(),
                encounter.status(),
                encounter.admissionTime(),
                encounter.dischargeTime(),
                diagnosis,
                List.of(),
                List.of(),
                List.of(),
                recent,
                OffsetDateTime.now(ZoneOffset.UTC),
                actor.userId(),
                false,
                List.of()
        );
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
        return events;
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

    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity entity = encounterMapper.selectById(id);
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
