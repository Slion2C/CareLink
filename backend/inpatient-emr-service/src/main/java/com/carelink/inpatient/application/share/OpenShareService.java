package com.carelink.inpatient.application.share;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterModels.InpatientSummary;
import com.carelink.inpatient.application.encounter.EncounterModels.TimelineEvent;
import com.carelink.inpatient.application.encounter.EncounterQueryService;
import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderQueryService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.NurseWorkloadDailyEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.NurseWorkloadDailyMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模块 J 对外只读共享服务（J-01～J-06）。全部方法只读，不写库。
 */
@Service
public class OpenShareService {

    private static final String ACTIVE = "ACTIVE";
    private static final String SUPERSEDED = "SUPERSEDED";
    private static final String RETURNED_QC = "RETURNED_QC";
    private static final String INPATIENT = "INPATIENT";

    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
    private final BedRepository bedRepository;
    private final RoomMapper roomMapper;
    private final RoomTypeMapper roomTypeMapper;
    private final CareLevelMapper careLevelMapper;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrArchiveMapper archiveMapper;
    private final NurseWorkloadDailyMapper workloadMapper;
    private final OrderQueryService orderQueryService;
    private final EncounterQueryService encounterQueryService;
    private final StaffPort staffPort;
    private final SqlSession sqlSession;
    private final Clock clock;

    public OpenShareService(
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            BedRepository bedRepository,
            RoomMapper roomMapper,
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            EmrRecordRepository emrRecordRepository,
            EmrArchiveMapper archiveMapper,
            NurseWorkloadDailyMapper workloadMapper,
            OrderQueryService orderQueryService,
            EncounterQueryService encounterQueryService,
            StaffPort staffPort,
            SqlSession sqlSession,
            Clock clock
    ) {
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
        this.bedRepository = bedRepository;
        this.roomMapper = roomMapper;
        this.roomTypeMapper = roomTypeMapper;
        this.careLevelMapper = careLevelMapper;
        this.emrRecordRepository = emrRecordRepository;
        this.archiveMapper = archiveMapper;
        this.workloadMapper = workloadMapper;
        this.orderQueryService = orderQueryService;
        this.encounterQueryService = encounterQueryService;
        this.staffPort = staffPort;
        this.sqlSession = sqlSession;
        this.clock = clock;
    }

    /** J-01：住院摘要（有效医嘱 + 对外可见归档病历 + 脱敏时间轴）。 */
    public InpatientSummary summary(String inpatientNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        OpenShareRules.assertScope(actor, OpenShareRules.SCOPE_INPATIENT_READ);
        flush();
        InpatientEncounterEntity encounter = requireEncounterByInpatientNo(inpatientNo);
        assertEncounterWard(actor, encounter);
        String encounterId = OpenShareRules.text(encounter.getId());
        List<String> diagnosis = encounter.getAdmissionDiagnosisName() == null
                || encounter.getAdmissionDiagnosisName().isBlank()
                ? List.of()
                : List.of(encounter.getAdmissionDiagnosisName());
        List<Order> activeOrders = loadActiveOrders(encounterId);
        List<EmrRecord> emrRecords = visibleEmrRecords(encounter.getId(), null, null);
        boolean qcNotice = emrRecords.stream().anyMatch(EmrRecord::qcRevisionNotice);
        List<TimelineEvent> timeline = encounterQueryService
                .timeline(encounterId, null, null, null, 1, 50)
                .items();
        return new InpatientSummary(
                encounterId,
                encounter.getInpatientNo(),
                OpenShareRules.text(encounter.getPatientId()),
                encounter.getStatus(),
                OpenShareRules.offset(encounter.getAdmissionTime()),
                OpenShareRules.offset(encounter.getDischargeTime()),
                diagnosis,
                encounterQueryService.dischargeDiagnosisOf(encounter.getId()),
                new ArrayList<>(activeOrders),
                new ArrayList<>(emrRecords),
                timeline,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
                actor.userId(),
                qcNotice,
                encounterQueryService.sourceManifestOf(
                        encounter.getId(), activeOrders.size(), emrRecords.size())
        );
    }

    /** J-02：住院状态（Encounter 视图）。 */
    public Encounter status(String inpatientNo) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        OpenShareRules.assertScope(actor, OpenShareRules.SCOPE_INPATIENT_READ);
        flush();
        InpatientEncounterEntity encounter = requireEncounterByInpatientNo(inpatientNo);
        assertEncounterWard(actor, encounter);
        return encounterQueryService.get(OpenShareRules.text(encounter.getId()));
    }

    /** J-03：病区空床，只返回可用的未锁未归档床位，不暴露患者姓名。 */
    public List<BedView> bedAvailability(
            String wardId,
            String roomTypeId,
            String careLevelId,
            Boolean isolationRequired
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        OpenShareRules.assertScope(actor, OpenShareRules.SCOPE_BED_READ);
        long wardKey = OpenShareRules.parseId(wardId, "病区编号");
        flush();
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, wardKey);
        WardAccessGuard.assertWardAccess(actor, ward, "无权访问该病区");
        if (!ACTIVE.equals(ward.getStatus())) {
            return List.of();
        }
        Long roomTypeKey = OpenShareRules.optionalId(roomTypeId, "病房类型编号");
        Long careLevelKey = OpenShareRules.optionalId(careLevelId, "护理级别编号");
        if (careLevelKey != null) {
            requireActiveCareLevel(careLevelKey);
        }
        List<BedEntity> beds = bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getWardId, ward.getId())
                .eq(BedEntity::getStatus, "AVAILABLE")
                .eq(BedEntity::getLocked, 0)
                .isNull(BedEntity::getArchivedAt)
                .orderByAsc(BedEntity::getBedNo)
                .orderByAsc(BedEntity::getId));
        if (beds.isEmpty()) {
            return List.of();
        }
        Map<Long, RoomEntity> rooms = new HashMap<>();
        for (RoomEntity room : roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>()
                .eq(RoomEntity::getWardId, ward.getId())
                .eq(RoomEntity::getStatus, ACTIVE))) {
            rooms.put(room.getId(), room);
        }
        Map<Long, RoomTypeEntity> types = new HashMap<>();
        Set<Long> typeIds = new HashSet<>();
        for (RoomEntity room : rooms.values()) {
            if (room.getRoomTypeId() != null) {
                typeIds.add(room.getRoomTypeId());
            }
        }
        if (!typeIds.isEmpty()) {
            for (RoomTypeEntity type : roomTypeMapper.selectList(new LambdaQueryWrapper<RoomTypeEntity>()
                    .in(RoomTypeEntity::getId, typeIds))) {
                types.put(type.getId(), type);
            }
        }
        boolean requireIsolation = Boolean.TRUE.equals(isolationRequired);
        List<BedView> result = new ArrayList<>();
        for (BedEntity bed : beds) {
            RoomEntity room = rooms.get(bed.getRoomId());
            if (room == null) {
                continue;
            }
            if (roomTypeKey != null && !roomTypeKey.equals(room.getRoomTypeId())) {
                continue;
            }
            if (requireIsolation && (room.getIsolationLevel() == null
                    || room.getIsolationLevel().isBlank()
                    || "NONE".equals(room.getIsolationLevel()))) {
                continue;
            }
            RoomTypeEntity type = room.getRoomTypeId() == null ? null : types.get(room.getRoomTypeId());
            result.add(new BedView(
                    OpenShareRules.text(bed.getId()),
                    OpenShareRules.text(bed.getWardId()),
                    OpenShareRules.text(bed.getRoomId()),
                    room.getRoomNo(),
                    bed.getBedNo(),
                    bed.getBedType(),
                    "AVAILABLE",
                    OpenShareRules.on(bed.getAddedBed()),
                    false,
                    null,
                    null,
                    null,
                    null,
                    type == null ? null : type.getDailyFee(),
                    null
            ));
        }
        // 床号自然序（2 床在 10 床前）：数据库字符串序不可靠，内存复排。
        result.sort(java.util.Comparator.comparing(BedView::bedCode, NaturalOrder.comparator())
                .thenComparing(BedView::bedId, java.util.Comparator.nullsLast(String::compareTo)));
        return List.copyOf(result);
    }

    /** J-04：有效医嘱，只返回 ACTIVE。 */
    public List<Order> activeOrders(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        OpenShareRules.assertScope(actor, OpenShareRules.SCOPE_ORDER_READ);
        long encounterKey = OpenShareRules.parseId(encounterId, "住院记录编号");
        flush();
        InpatientEncounterEntity encounter = requireEncounter(encounterKey);
        assertEncounterWard(actor, encounter);
        return loadActiveOrders(OpenShareRules.text(encounterKey));
    }

    /** J-05：对外只读病历元数据，未归档草稿不外露，质控退回仅露有效版本提醒。 */
    public List<EmrRecord> emrRecords(String encounterId, String recordType, String status) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        OpenShareRules.assertScope(actor, OpenShareRules.SCOPE_EMR_READ);
        long encounterKey = OpenShareRules.parseId(encounterId, "住院记录编号");
        flush();
        InpatientEncounterEntity encounter = requireEncounter(encounterKey);
        assertEncounterWard(actor, encounter);
        return visibleEmrRecords(encounterKey, OpenShareRules.optional(recordType), OpenShareRules.optional(status));
    }

    /** J-06：只读读取护士工作量日统计，绝不触发重算或写库。 */
    public List<NurseWorkload> workload(String wardId, String date, String shiftCode) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        OpenShareRules.assertScope(actor, OpenShareRules.SCOPE_WORKLOAD_READ);
        long wardKey = OpenShareRules.parseId(wardId, "病区编号");
        LocalDate day = OpenShareRules.dateOrToday(date, clock);
        String shift = OpenShareRules.optionalOneOf(shiftCode, OpenShareRules.SHIFTS, "班次");
        flush();
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, wardKey);
        WardAccessGuard.assertWardAccess(actor, ward, "无权访问该病区");
        LambdaQueryWrapper<NurseWorkloadDailyEntity> query = new LambdaQueryWrapper<NurseWorkloadDailyEntity>()
                .eq(NurseWorkloadDailyEntity::getWardId, wardKey)
                .eq(NurseWorkloadDailyEntity::getStatDate, day);
        if (shift != null) {
            query.eq(NurseWorkloadDailyEntity::getShiftCode, shift);
        }
        query.orderByAsc(NurseWorkloadDailyEntity::getNurseId)
                .orderByAsc(NurseWorkloadDailyEntity::getShiftCode);
        Map<Long, String> names = new HashMap<>();
        List<NurseWorkload> result = new ArrayList<>();
        for (NurseWorkloadDailyEntity row : workloadMapper.selectList(query)) {
            result.add(new NurseWorkload(
                    OpenShareRules.text(row.getWardId()),
                    OpenShareRules.text(row.getNurseId()),
                    nurseName(row.getNurseId(), names),
                    row.getStatDate(),
                    row.getShiftCode(),
                    row.getTaskTotal() == null ? 0 : row.getTaskTotal(),
                    row.getTaskCompleted() == null ? 0 : row.getTaskCompleted(),
                    row.getTaskSkipped() == null ? 0 : row.getTaskSkipped(),
                    row.getTaskPending() == null ? 0 : row.getTaskPending(),
                    row.getWorkloadPoints(),
                    OpenShareRules.offset(row.getGeneratedAt())
            ));
        }
        return List.copyOf(result);
    }

    private List<Order> loadActiveOrders(String encounterId) {
        List<Order> result = new ArrayList<>();
        int page = 1;
        while (page <= 100) {
            var pageResult = orderQueryService.list(encounterId, ACTIVE, null, page, 100);
            result.addAll(pageResult.items());
            if (page >= pageResult.pages()) {
                break;
            }
            page++;
        }
        return List.copyOf(result);
    }

    private List<EmrRecord> visibleEmrRecords(long encounterId, String recordType, String status) {
        List<EmrRecordEntity> records = emrRecordRepository.selectList(EmrRecordOrdering.applyOrder(
                new QueryWrapper<EmrRecordEntity>()
                        .eq("encounter_id", encounterId)
                        .eq("emr_category", INPATIENT)));
        if (records.isEmpty()) {
            return List.of();
        }
        List<Long> recordIds = records.stream().map(EmrRecordEntity::getId).toList();
        List<EmrArchiveEntity> allArchives = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .in(EmrArchiveEntity::getRecordId, recordIds)
                .orderByDesc(EmrArchiveEntity::getArchivedAt)
                .orderByDesc(EmrArchiveEntity::getId));
        Map<Long, List<EmrArchiveEntity>> archivesByRecord = new LinkedHashMap<>();
        for (EmrArchiveEntity archive : allArchives) {
            archivesByRecord.computeIfAbsent(archive.getRecordId(), ignored -> new ArrayList<>()).add(archive);
        }
        List<EmrRecord> visible = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            List<EmrArchiveEntity> archives = archivesByRecord.getOrDefault(record.getId(), List.of());
            boolean hasArchiveHistory = archives.stream()
                    .anyMatch(archive -> ACTIVE.equals(archive.getStatus()) || SUPERSEDED.equals(archive.getStatus()));
            if (!hasArchiveHistory) {
                continue;
            }
            EmrArchiveEntity latestActive = archives.stream()
                    .filter(archive -> ACTIVE.equals(archive.getStatus()))
                    .findFirst()
                    .orElse(null);
            String currentVersionId;
            boolean qcRevisionNotice;
            if (latestActive != null) {
                currentVersionId = OpenShareRules.text(latestActive.getVersionId());
                qcRevisionNotice = RETURNED_QC.equals(record.getReviewStage())
                        || archives.stream().anyMatch(archive -> Integer.valueOf(1).equals(archive.getQcRevisionNotice()));
            } else {
                currentVersionId = null;
                qcRevisionNotice = true;
            }
            if (recordType != null && !recordType.equals(record.getRecordType())) {
                continue;
            }
            if (status != null && !status.equals(record.getStatus())) {
                continue;
            }
            visible.add(toOpenRecord(record, currentVersionId, qcRevisionNotice));
        }
        return List.copyOf(visible);
    }

    private EmrRecord toOpenRecord(EmrRecordEntity record, String currentVersionId, boolean qcRevisionNotice) {
        return new EmrRecord(
                OpenShareRules.text(record.getId()),
                record.getRecordNo(),
                record.getEmrCategory(),
                OpenShareRules.text(record.getEncounterId()),
                OpenShareRules.text(record.getRegistrationId()),
                OpenShareRules.text(record.getPatientId()),
                record.getRecordType(),
                record.getTitle(),
                record.getRecordDate(),
                record.getRecordSeq(),
                OpenShareRules.text(record.getTemplateId()),
                record.getTemplateVersion(),
                OpenShareRules.text(record.getAuthorDoctorId()),
                OpenShareRules.text(record.getDepartmentId()),
                record.getStatus(),
                record.getReviewStage(),
                record.getDueRule(),
                OpenShareRules.offset(record.getDueAt()),
                record.getQcStatus(),
                record.getQcReturnReason(),
                qcRevisionNotice,
                currentVersionId,
                record.getCreationSource(),
                OpenShareRules.offset(record.getSignedAt()),
                OpenShareRules.text(record.getSignedBy()),
                OpenShareRules.offset(record.getArchivedAt()),
                record.getVersion(),
                OpenShareRules.offset(record.getCreatedAt())
        );
    }

    private InpatientEncounterEntity requireEncounterByInpatientNo(String inpatientNo) {
        String value = OpenShareRules.optional(inpatientNo);
        if (value == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getInpatientNo, value)
                .last("LIMIT 1"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientEncounterEntity requireEncounter(long encounterId) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(encounterId);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private void assertEncounterWard(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        if (encounter.getWardId() == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, encounter.getWardId());
        com.carelink.inpatient.application.emr.ClinicalAccess.assertWardOrResponsible(
                actor, encounter, ward.getWardCode(), staffPort, "无权访问该病区");
    }

    private void requireActiveCareLevel(long careLevelId) {
        CareLevelEntity level = careLevelMapper.selectById(careLevelId);
        if (level == null) {
            throw new DomainExceptions.ResourceNotFoundException("护理级别不存在");
        }
        if (!ACTIVE.equals(level.getStatus())) {
            throw new DomainExceptions.StateConflictException("护理级别未启用");
        }
    }

    private String nurseName(Long nurseId, Map<Long, String> names) {
        if (nurseId == null) {
            return null;
        }
        if (names.containsKey(nurseId)) {
            return names.get(nurseId);
        }
        String name = null;
        try {
            StaffPort.NurseBrief nurse = staffPort.getNurse(Long.toString(nurseId));
            if (nurse != null && nurse.nurseName() != null && !nurse.nurseName().isBlank()) {
                name = nurse.nurseName();
            }
        } catch (RuntimeException ex) {
            name = null;
        }
        names.put(nurseId, name);
        return name;
    }

    private void flush() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }
}
