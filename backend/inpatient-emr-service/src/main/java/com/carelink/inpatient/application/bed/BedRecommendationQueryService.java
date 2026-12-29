package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.admission.AdmissionModels.TemporaryBedOptions;
import com.carelink.inpatient.application.bed.BedModels.BedCandidate;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendation;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendationRequest;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.application.common.PageResult;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class BedRecommendationQueryService {

    private static final String TYPE_BED = "BED_ASSIGNMENT";
    private static final Set<String> UNAVAILABLE = Set.of("DISABLED", "MAINTENANCE", "CLEANING");
    private static final DurationHolder RECOMMENDATION_TTL = new DurationHolder(30);

    private final BedDomainSupport support;
    private final TemporaryBedService temporaryBedService;
    private final IdempotencyGuard idempotencyGuard;
    private final StaffPort staffPort;
    private final BedRepository bedRepository;
    private final RoomMapper roomMapper;
    private final WardRepository wardRepository;
    private final RoomTypeMapper roomTypeMapper;
    private final CareLevelMapper careLevelMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final InpatientApplicationMapper applicationMapper;
    private final PatientPort patientPort;
    private final AiRecommendationMapper recommendationMapper;
    private final SqlSession sqlSession;
    private final BedOccupantGenderSupport occupantGenders;

    public BedRecommendationQueryService(
            BedDomainSupport support,
            TemporaryBedService temporaryBedService,
            IdempotencyGuard idempotencyGuard,
            StaffPort staffPort
    ) {
        this.support = support;
        this.temporaryBedService = temporaryBedService;
        this.idempotencyGuard = idempotencyGuard;
        this.staffPort = staffPort;
        this.bedRepository = support.bedRepository;
        this.roomMapper = support.roomMapper;
        this.wardRepository = support.wardRepository;
        this.roomTypeMapper = support.roomTypeMapper;
        this.careLevelMapper = support.careLevelMapper;
        this.encounterRepository = support.encounterRepository;
        this.applicationMapper = support.applicationMapper;
        this.patientPort = support.patientPort;
        this.recommendationMapper = support.recommendationMapper;
        this.sqlSession = support.sqlSession;
        this.occupantGenders = new BedOccupantGenderSupport(bedRepository, encounterRepository, patientPort);
    }

    public PageResult<BedView> availability(
            String departmentId,
            String wardId,
            String roomTypeId,
            String careLevelId,
            Boolean isolationRequired,
            int page,
            int size
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (page < 1 || size < 1 || size > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须满足 page>=1 且 1<=size<=100");
        }
        Long department = BedDomainSupport.optionalId(departmentId, "科室编号");
        Long ward = BedDomainSupport.optionalId(wardId, "病区编号");
        Long roomType = BedDomainSupport.optionalId(roomTypeId, "房型编号");
        requireActiveCareLevel(BedDomainSupport.optionalId(careLevelId, "护理级别编号"));
        // DB 分页：病区维度（小表）先按科室/病区/数据范围/隔离支持收敛，
        // 病房按房型/隔离等级收敛，床位 selectPage 按床号自然序排序键分页，
        // 不再全量载入空床内存过滤排序截页。
        boolean isolation = Boolean.TRUE.equals(isolationRequired);
        List<WardEntity> wards = wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getStatus, "ACTIVE")
                .eq(department != null, WardEntity::getDepartmentId, department)
                .eq(ward != null, WardEntity::getId, ward));
        // 数据范围：只返回本人病区/本科室病区的空床（ADMIN/QC 不限）；
        // 病区/科室未命中时与床位看板同一口径回落责任关系（责任患者所在病区、
        // 待分床患者拟入科室病区），联调科室编号未对齐/wardIds 未下发时不误报 0 张空床。
        Set<Long> responsibleWardIds = responsibleWardIds(actor, wards);
        List<Long> allowedWardIds = wards.stream()
                .filter(candidate -> ClinicalAccess.canReadWard(
                        actor, candidate.getDepartmentId(), candidate.getId(), candidate.getWardCode())
                        || responsibleWardIds.contains(candidate.getId()))
                .filter(candidate -> !isolation
                        || (candidate.getIsolationSupported() != null
                        && candidate.getIsolationSupported() != 0))
                .map(WardEntity::getId)
                .filter(Objects::nonNull)
                .toList();
        if (allowedWardIds.isEmpty()) {
            return PageResult.of(List.of(), page, size, 0);
        }
        QueryWrapper<RoomEntity> roomQuery = new QueryWrapper<RoomEntity>()
                .in("ward_id", allowedWardIds)
                .eq("status", "ACTIVE")
                .eq(roomType != null, "room_type_id", roomType);
        if (isolation) {
            roomQuery.isNotNull("isolation_level").ne("isolation_level", "NONE");
        }
        List<RoomEntity> rooms = roomMapper.selectList(roomQuery);
        if (rooms.isEmpty()) {
            return PageResult.of(List.of(), page, size, 0);
        }
        Map<Long, RoomEntity> roomById = new HashMap<>();
        rooms.forEach(room -> roomById.put(room.getId(), room));
        String allowedWardIdList = allowedWardIds.stream()
                .map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
        Page<BedEntity> result = bedRepository.selectPage(new Page<>(page, size),
                new QueryWrapper<BedEntity>()
                        .in("room_id", roomById.keySet())
                        .eq("status", "AVAILABLE")
                        .isNull("archived_at")
                        .and(wrapper -> wrapper.isNull("is_locked")
                                .or().eq("is_locked", 0))
                        .and(wrapper -> wrapper.isNull("ward_id")
                                .or().apply("ward_id IN (" + allowedWardIdList + ")"))
                        .orderByAsc("(CASE WHEN bed_no_sort_key IS NULL THEN 1 ELSE 0 END),"
                                + " bed_no_sort_key, bed_no, id"));
        List<Long> roomTypeIds = result.getRecords().stream()
                .map(bed -> roomById.get(bed.getRoomId()))
                .filter(Objects::nonNull)
                .map(RoomEntity::getRoomTypeId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, RoomTypeEntity> roomTypes = new HashMap<>();
        if (!roomTypeIds.isEmpty()) {
            roomTypeMapper.selectBatchIds(roomTypeIds).forEach(type -> {
                if (type.getId() != null) {
                    roomTypes.put(type.getId(), type);
                }
            });
        }
        List<BedView> pageItems = new ArrayList<>();
        for (BedEntity bed : result.getRecords()) {
            RoomEntity room = roomById.get(bed.getRoomId());
            pageItems.add(toBed(bed, room,
                    room == null ? null : roomTypes.get(room.getRoomTypeId())));
        }
        return PageResult.of(pageItems, page, size, result.getTotal());
    }

    /**
     * 责任关系回落的病区集合：本人责任的在院/预住院/待出院患者所在病区，
     * 以及待分床（预住院）患者拟入科室下的候选病区。已按病区/科室命中的
     * 病区不重复查住院记录；无未命中候选时不查。
     */
    private Set<Long> responsibleWardIds(AuthenticatedActor actor, List<WardEntity> wards) {
        if (actor.isOutpatientWorkstation() || encounterRepository == null || wards == null) {
            return Set.of();
        }
        List<WardEntity> unmatched = wards.stream()
                .filter(ward -> ward.getId() != null && !ClinicalAccess.canReadWard(
                        actor, ward.getDepartmentId(), ward.getId(), ward.getWardCode()))
                .toList();
        if (unmatched.isEmpty()) {
            return Set.of();
        }
        List<Long> wardIds = unmatched.stream().map(WardEntity::getId).toList();
        List<Long> departmentIds = unmatched.stream()
                .map(WardEntity::getDepartmentId).filter(Objects::nonNull).distinct().toList();
        List<InpatientEncounterEntity> encounters = encounterRepository.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .in(InpatientEncounterEntity::getStatus,
                                "PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE")
                        .and(wrapper -> {
                            wrapper.in(InpatientEncounterEntity::getWardId, wardIds);
                            if (!departmentIds.isEmpty()) {
                                wrapper.or(inner -> inner
                                        .eq(InpatientEncounterEntity::getStatus, "PRE_ADMISSION")
                                        .in(InpatientEncounterEntity::getAdmittingDepartmentId, departmentIds));
                            }
                        }));
        if (encounters == null || encounters.isEmpty()) {
            return Set.of();
        }
        Set<Long> responsibleIds = ClinicalAccess.responsibleEncounterIds(actor, encounters, staffPort);
        if (responsibleIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> allowed = new java.util.HashSet<>();
        for (InpatientEncounterEntity encounter : encounters) {
            if (encounter == null || !responsibleIds.contains(encounter.getId())) {
                continue;
            }
            for (WardEntity ward : unmatched) {
                if (Objects.equals(encounter.getWardId(), ward.getId())
                        || ("PRE_ADMISSION".equals(encounter.getStatus())
                        && ward.getDepartmentId() != null
                        && Objects.equals(encounter.getAdmittingDepartmentId(), ward.getDepartmentId()))) {
                    allowed.add(ward.getId());
                }
            }
        }
        return allowed;
    }

    public BedRecommendation recommend(String encounterId, String idempotencyKey, BedRecommendationRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.NURSE, RoleCode.HEAD_NURSE);
        long id = BedDomainSupport.requiredId(encounterId, "住院记录编号");
        BedRecommendationRequest safe = command == null
                ? new BedRecommendationRequest(null, null, null, null, null, null)
                : command;
        validateRecommendation(safe);
        return idempotencyGuard.execute(actor.userId(), "C-04:" + id, idempotencyKey, support.canonical(safe), () -> {
            InpatientEncounterEntity encounter = support.requireOpenEncounter(id);
            String gender = patientGender(encounter);
            requireActiveCareLevel(BedDomainSupport.optionalId(safe.careLevelId(), "护理级别编号"));
            Long preferredType = BedDomainSupport.optionalId(safe.roomTypePreferenceId(), "房型编号");
            requireActiveRoomType(preferredType);
            ScoreContext context = new ScoreContext(
                    encounter.getAdmittingDepartmentId(), gender, encounter.getId(), encounter.getWardId());
            // D-04：隔离需求以入院申请事实为准，客户端传 false 不能降级硬约束。
            InpatientApplicationEntity application = applicationOf(encounter);
            boolean isolationRequired = Boolean.TRUE.equals(safe.isolationRequired())
                    || (application != null && BedDomainSupport.flag(application.getIsolationRequired()));
            String isolationType = application != null && BedDomainSupport.flag(application.getIsolationRequired())
                    && application.getIsolationType() != null && !application.getIsolationType().isBlank()
                    ? application.getIsolationType() : safe.isolationType();
            List<BedCandidate> candidates = scoreBeds(
                    context,
                    isolationRequired,
                    isolationType,
                    Boolean.TRUE.equals(safe.preferCostEfficient()),
                    preferredType);
            Ranked ranked = new Ranked(candidates, "RULE", null, null, new BigDecimal("0.550"));
            return support.write(() -> storeRecommendation(actor, encounter, safe, ranked));
        });
    }

    /**
     * 申请级床位推荐：使用申请单字段与患者性别评分，写 ai_recommendation(application_id, encounter_id=null)，
     * 不占用床位、不修改业务状态；事务由调用方或本方法 REQUIRED 事务保证。
     */
    public BedRecommendation recommendForApplication(
            InpatientApplicationEntity application,
            String roomTypePreferenceId,
            Boolean preferCostEfficient
    ) {
        if (application == null || application.getId() == null) {
            throw new DomainExceptions.ValidationException("住院申请不能为空");
        }
        requireActiveCareLevel(application.getExpectedCareLevelId());
        Long preferred = BedDomainSupport.optionalId(roomTypePreferenceId, "房型编号");
        if (preferred == null) {
            preferred = application.getPreferredRoomTypeId();
        }
        requireActiveRoomType(preferred);
        String gender = applicationGender(application);
        ScoreContext context = new ScoreContext(
                application.getTargetDepartmentId(), gender, null, null);
        Long effectivePreferred = preferred;
        List<BedCandidate> candidates = scoreBeds(
                context,
                BedDomainSupport.flag(application.getIsolationRequired()),
                application.getIsolationType(),
                Boolean.TRUE.equals(preferCostEfficient),
                effectivePreferred);
        Ranked ranked = new Ranked(candidates, "RULE", null, null, new BigDecimal("0.550"));
        return support.write(() -> storeApplicationRecommendation(
                application, roomTypePreferenceId, preferCostEfficient, effectivePreferred, ranked));
    }

    /** 无可用床位时的临时加床选项：按配置上限与拟收治科室是否存在启用病区/病房判断。 */
    public TemporaryBedOptions temporaryBedOptions(Long departmentId) {
        if (departmentId == null) {
            return new TemporaryBedOptions(false, false);
        }
        List<WardEntity> wards = wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getStatus, "ACTIVE")
                .eq(WardEntity::getDepartmentId, departmentId));
        if (wards.isEmpty()) {
            return new TemporaryBedOptions(false, false);
        }
        List<Long> wardIds = wards.stream().map(WardEntity::getId).filter(Objects::nonNull).toList();
        if (wardIds.isEmpty()) {
            return new TemporaryBedOptions(false, false);
        }
        List<RoomEntity> rooms = roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>()
                .in(RoomEntity::getWardId, wardIds)
                .eq(RoomEntity::getStatus, "ACTIVE"));
        if (rooms.isEmpty()) {
            return new TemporaryBedOptions(false, false);
        }
        int limit = temporaryBedService.tempBedLimit();
        boolean hasCapacity = false;
        for (WardEntity ward : wards) {
            boolean wardHasRoom = rooms.stream().anyMatch(room -> Objects.equals(room.getWardId(), ward.getId()));
            if (wardHasRoom && temporaryBedService.tempBedCount(ward.getId()) < limit) {
                hasCapacity = true;
                break;
            }
        }
        return new TemporaryBedOptions(true, !hasCapacity);
    }

    private static String limit(String value, int max, String label) {
        String text = BedDomainSupport.optional(value);
        if (text != null && text.length() > max) {
            throw new DomainExceptions.ValidationException(label + "不能超过 " + max + " 字");
        }
        return text;
    }

    private void validateRecommendation(BedRecommendationRequest command) {
        BedDomainSupport.optionalId(command.careLevelId(), "护理级别编号");
        BedDomainSupport.optionalId(command.roomTypePreferenceId(), "房型编号");
        if (command.isolationType() != null && !command.isolationType().isBlank()) {
            BedDomainSupport.oneOf(command.isolationType(), BedDomainSupport.ISOLATION_LEVELS, "隔离类型");
        }
        limit(command.expectedAdmissionTime(), 40, "预计入院时间");
    }

    /** 可用床位及批量预加载的病房/病区/房型，避免评分与列表逐床查房、查病区、查房型的 N+1。 */
    private record BedContext(
            List<BedEntity> beds,
            Map<Long, RoomEntity> rooms,
            Map<Long, WardEntity> wards,
            Map<Long, RoomTypeEntity> roomTypes
    ) {
        private static BedContext empty() {
            return new BedContext(List.of(), Map.of(), Map.of(), Map.of());
        }
    }

    private BedContext availableBedContext(
            Long departmentId, Long wardId, Long roomTypeId, boolean isolationRequired) {
        List<WardEntity> wards = wardRepository.selectList(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getStatus, "ACTIVE")
                .eq(departmentId != null, WardEntity::getDepartmentId, departmentId)
                .eq(wardId != null, WardEntity::getId, wardId));
        if (wards.isEmpty()) {
            return BedContext.empty();
        }
        Map<Long, WardEntity> wardById = new HashMap<>();
        for (WardEntity ward : wards) {
            wardById.put(ward.getId(), ward);
        }
        List<RoomEntity> rooms = roomMapper.selectList(new LambdaQueryWrapper<RoomEntity>()
                .in(RoomEntity::getWardId, wardById.keySet())
                .eq(RoomEntity::getStatus, "ACTIVE"));
        Map<Long, RoomEntity> roomById = new HashMap<>();
        for (RoomEntity room : rooms) {
            if (roomTypeId != null && !roomTypeId.equals(room.getRoomTypeId())) {
                continue;
            }
            WardEntity ward = wardById.get(room.getWardId());
            if (isolationRequired && !isolationRoom(ward, room, null)) {
                continue;
            }
            roomById.put(room.getId(), room);
        }
        if (roomById.isEmpty()) {
            return BedContext.empty();
        }
        List<BedEntity> beds = bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                .in(BedEntity::getRoomId, roomById.keySet())
                .eq(BedEntity::getStatus, "AVAILABLE")
                .isNull(BedEntity::getArchivedAt));
        List<BedEntity> open = new ArrayList<>();
        for (BedEntity bed : beds) {
            if (!BedDomainSupport.flag(bed.getLocked())) {
                open.add(bed);
            }
        }
        List<Long> roomTypeIds = roomById.values().stream()
                .map(RoomEntity::getRoomTypeId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, RoomTypeEntity> roomTypes = new HashMap<>();
        if (!roomTypeIds.isEmpty()) {
            for (RoomTypeEntity type : roomTypeMapper.selectBatchIds(roomTypeIds)) {
                if (type.getId() != null) {
                    roomTypes.put(type.getId(), type);
                }
            }
        }
        return new BedContext(open, roomById, wardById, roomTypes);
    }

    private record ScoreContext(
            Long departmentId,
            String patientGender,
            Long excludeEncounterId,
            Long sameWardId
    ) {
    }

    private List<BedCandidate> scoreBeds(
            ScoreContext context,
            boolean isolationRequired,
            String isolationType,
            boolean preferCost,
            Long preferredType
    ) {
        Map<Long, String> occupantGender = occupantGenderByRoom(context.excludeEncounterId());
        BedContext beds = availableBedContext(context.departmentId(), null, null, false);
        List<DraftBed> drafts = new ArrayList<>();
        for (BedEntity bed : beds.beds()) {
            RoomEntity room = beds.rooms().get(bed.getRoomId());
            WardEntity ward = room == null ? null : beds.wards().get(room.getWardId());
            if (room == null || ward == null || !"ACTIVE".equals(room.getStatus()) || !"ACTIVE".equals(ward.getStatus())) {
                continue;
            }
            if (!Objects.equals(ward.getDepartmentId(), context.departmentId())) {
                continue;
            }
            if (!genderAllows(context.patientGender(), room, occupantGender)) {
                continue;
            }
            if (isolationRequired && !isolationRoom(ward, room, isolationType)) {
                continue;
            }
            RoomTypeEntity type = room.getRoomTypeId() == null
                    ? null : beds.roomTypes().get(room.getRoomTypeId());
            drafts.add(scoreOne(context, bed, room, type, ward.getWardName(), preferredType, preferCost));
        }
        drafts.sort(Comparator.comparingInt(DraftBed::score).reversed()
                .thenComparing(draft -> draft.bed.getBedNo(), Comparator.nullsLast(String::compareTo)));
        List<BedCandidate> candidates = new ArrayList<>();
        int rank = 1;
        for (DraftBed draft : drafts) {
            candidates.add(draft.toCandidate(rank++));
        }
        return List.copyOf(candidates);
    }

    private DraftBed scoreOne(
            ScoreContext context,
            BedEntity bed,
            RoomEntity room,
            RoomTypeEntity type,
            String wardName,
            Long preferredType,
            boolean preferCost
    ) {
        DraftBed draft = new DraftBed(bed, room, type, wardName);
        draft.hard.add("BED_AVAILABLE");
        draft.hard.add("SAME_DEPARTMENT");
        draft.hard.add(room.getGenderRestriction() == null ? "GENDER_MIXED" : "GENDER_" + room.getGenderRestriction());
        if (room.getIsolationLevel() != null && !"NONE".equals(room.getIsolationLevel())) {
            draft.hard.add("ISOLATION_" + room.getIsolationLevel());
        }
        if (preferredType != null && preferredType.equals(room.getRoomTypeId())) {
            draft.score += 40;
            draft.reasons.add("房型偏好匹配");
        }
        BigDecimal effectiveFee = BedModels.TemporaryBedFee.resolveDailyFee(
                BedDomainSupport.flag(bed.getAddedBed()), bed.getRemark(), type == null ? null : type.getDailyFee());
        if (preferCost && effectiveFee != null) {
            int fee = effectiveFee.setScale(0, RoundingMode.HALF_UP).intValue();
            draft.score += Math.max(0, 500 - Math.min(fee, 500));
            draft.reasons.add("费用优先");
        }
        if (!BedDomainSupport.flag(bed.getAddedBed())) {
            draft.score += 25;
            draft.reasons.add("优先非加床");
        } else {
            draft.reasons.add("临时加床");
        }
        if (context.sameWardId() != null && context.sameWardId().equals(bed.getWardId())) {
            draft.score += 15;
            draft.reasons.add("同病区");
        }
        if (draft.reasons.isEmpty()) {
            draft.reasons.add("满足硬约束");
        }
        return draft;
    }

    private BedRecommendation storeRecommendation(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            BedRecommendationRequest request,
            Ranked ranked
    ) {
        LocalDateTime now = support.utcNow();
        Long actorId = BedDomainSupport.actorId(actor);
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setEncounterId(encounter.getId());
        entity.setRecommendationType(BedDomainSupport.TYPE_BED);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(support.json(request));
        entity.setCandidatesJson(support.json(ranked.candidates));
        entity.setRecommendedJson(ranked.candidates.isEmpty() ? "{}" : support.json(ranked.candidates.get(0)));
        entity.setExplanation("按性别、隔离和空床硬约束筛选后排序，未直接占用床位");
        entity.setExpiresAt(now.plusMinutes(RECOMMENDATION_TTL.minutes));
        entity.setConfidence(ranked.confidence);
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        return toRecommendation(shown, ranked.candidates);
    }

    private BedRecommendation storeApplicationRecommendation(
            InpatientApplicationEntity application,
            String roomTypePreferenceId,
            Boolean preferCostEfficient,
            Long preferredType,
            Ranked ranked
    ) {
        LocalDateTime now = support.utcNow();
        Long actorId = BedDomainSupport.actorId(ActorContext.requireStaff());
        Map<String, Object> input = new java.util.LinkedHashMap<>();
        input.put("applicationId", BedDomainSupport.text(application.getId()));
        input.put("departmentId", BedDomainSupport.text(application.getTargetDepartmentId()));
        input.put("roomTypePreferenceId", BedDomainSupport.text(preferredType));
        input.put("preferCostEfficient", Boolean.TRUE.equals(preferCostEfficient));
        input.put("isolationRequired", BedDomainSupport.flag(application.getIsolationRequired()));
        if (application.getIsolationType() != null) {
            input.put("isolationType", application.getIsolationType());
        }
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setApplicationId(application.getId());
        entity.setEncounterId(null);
        entity.setRecommendationType(BedDomainSupport.TYPE_BED);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(support.json(input));
        entity.setCandidatesJson(support.json(ranked.candidates));
        entity.setRecommendedJson(ranked.candidates.isEmpty() ? "{}" : support.json(ranked.candidates.get(0)));
        entity.setExplanation("申请级床位推荐：按性别、隔离和空床硬约束筛选后排序，未直接占用床位");
        entity.setExpiresAt(now.plusMinutes(RECOMMENDATION_TTL.minutes));
        entity.setConfidence(ranked.confidence);
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        return new BedRecommendation(
                BedDomainSupport.text(shown.getId()),
                null,
                shown.getEngine(),
                ranked.candidates,
                BedDomainSupport.utc(shown.getExpiresAt()),
                shown.getConfidence(),
                BedDomainSupport.utc(shown.getCreatedAt() == null ? now : shown.getCreatedAt())
        );
    }

    String applicationGender(InpatientApplicationEntity application) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                BedDomainSupport.text(application.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_APPLICATION,
                        BedDomainSupport.text(application.getId()),
                        null,
                        BedDomainSupport.text(application.getSourceRegistrationId())
                )
        );
        if (patient == null) {
            throw new DomainExceptions.ResourceNotFoundException("患者不存在");
        }
        return patient.gender();
    }

    private void requireActiveCareLevel(Long id) {
        if (id == null) {
            return;
        }
        CareLevelEntity level = careLevelMapper.selectById(id);
        if (level == null) {
            throw new DomainExceptions.ResourceNotFoundException("护理级别不存在");
        }
        if (!"ACTIVE".equals(level.getStatus())) {
            throw new DomainExceptions.StateConflictException("护理级别未启用");
        }
    }

    private void requireActiveRoomType(Long id) {
        if (id == null) {
            return;
        }
        RoomTypeEntity type = roomTypeMapper.selectById(id);
        if (type == null) {
            throw new DomainExceptions.ResourceNotFoundException("房型不存在");
        }
        if (!"ACTIVE".equals(type.getStatus())) {
            throw new DomainExceptions.StateConflictException("房型未启用");
        }
    }

    private BedView toBed(BedEntity bed, RoomEntity room, RoomTypeEntity type) {
        return new BedView(
                BedDomainSupport.text(bed.getId()),
                BedDomainSupport.text(bed.getWardId()),
                BedDomainSupport.text(bed.getRoomId()),
                room == null ? null : room.getRoomNo(),
                bed.getBedNo(),
                bed.getBedType(),
                bed.getStatus(),
                BedDomainSupport.flag(bed.getAddedBed()),
                BedDomainSupport.flag(bed.getLocked()),
                bed.getLockReason(),
                BedDomainSupport.text(bed.getCurrentEncounterId()),
                BedDomainSupport.utc(bed.getCleaningUntil()),
                BedDomainSupport.utc(bed.getArchivedAt()),
                // 临时床展示其定价日费，无标记回退房型标准价（与计费取价一致）。
                BedModels.TemporaryBedFee.resolveDailyFee(
                        BedDomainSupport.flag(bed.getAddedBed()), bed.getRemark(),
                        type == null ? null : type.getDailyFee()),
                unavailableReason(bed)
        );
    }

    private String unavailableReason(BedEntity bed) {
        if (bed.getStatus() == null || !BedDomainSupport.UNAVAILABLE.contains(bed.getStatus())) {
            return null;
        }
        String remark = BedModels.TemporaryBedFee.stripMarker(
                BedApprovalMarks.visible(bed.getRemark()));
        if (remark != null && !remark.isBlank()) {
            return remark;
        }
        return bed.getStatus();
    }

    private BedRecommendation toRecommendation(AiRecommendationEntity entity, List<BedCandidate> candidates) {
        return new BedRecommendation(
                BedDomainSupport.text(entity.getId()),
                BedDomainSupport.text(entity.getEncounterId()),
                entity.getEngine(),
                candidates,
                BedDomainSupport.utc(entity.getExpiresAt()),
                entity.getConfidence(),
                BedDomainSupport.utc(entity.getCreatedAt() == null ? support.utcNow() : entity.getCreatedAt())
        );
    }

    private record DurationHolder(int minutes) {
    }

    private record Ranked(
            List<BedCandidate> candidates,
            String engine,
            String modelName,
            String promptVersion,
            BigDecimal confidence
    ) {
    }

    private final class DraftBed {
        private final BedEntity bed;
        private final RoomEntity room;
        private final RoomTypeEntity type;
        private final String wardName;
        private int score;
        private final List<String> reasons = new ArrayList<>();
        private final List<String> hard = new ArrayList<>();

        private DraftBed(BedEntity bed, RoomEntity room, RoomTypeEntity type, String wardName) {
            this.bed = bed;
            this.room = room;
            this.type = type;
            this.wardName = wardName;
        }

        private int score() {
            return score;
        }

        private BedCandidate toCandidate(int rank) {
            return new BedCandidate(
                    rank,
                    BedDomainSupport.text(bed.getId()),
                    bed.getBedNo(),
                    BedDomainSupport.text(bed.getRoomId()),
                    room.getRoomNo(),
                    BedDomainSupport.text(bed.getWardId()),
                    type == null ? null : type.getTypeName(),
                    score,
                    List.copyOf(reasons),
                    List.copyOf(hard),
                    // 候选预估日费与计费一致：临时床取其定价，无标记回退标准价。
                    BedModels.TemporaryBedFee.resolveDailyFee(
                            BedDomainSupport.flag(bed.getAddedBed()), bed.getRemark(),
                            type == null ? null : type.getDailyFee()),
                    wardName
            );
        }
    }

    Map<Long, String> occupantGenderByRoom(Long currentEncounterId) {
        return occupantGenders.occupantGenderByRoom(currentEncounterId);
    }

    boolean genderAllows(String patientGender, RoomEntity room, Map<Long, String> occupantGender) {
        return BedOccupantGenderSupport.genderAllows(patientGender, room, occupantGender);
    }

    boolean isolationRoom(WardEntity ward, RoomEntity room, String isolationType) {
        return BedOccupantGenderSupport.isolationRoom(ward, room, isolationType);
    }

    String patientGender(InpatientEncounterEntity encounter) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                BedDomainSupport.text(encounter.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                        null,
                        BedDomainSupport.text(encounter.getId()),
                        null
                )
        );
        if (patient == null) {
            throw new DomainExceptions.ResourceNotFoundException("患者不存在");
        }
        return patient.gender();
    }


    InpatientApplicationEntity applicationOf(InpatientEncounterEntity encounter) {
        if (encounter == null || encounter.getApplicationId() == null || applicationMapper == null) {
            return null;
        }
        return applicationMapper.selectById(encounter.getApplicationId());
    }

}
