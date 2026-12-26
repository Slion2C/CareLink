package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionModels.TemporaryBedOptions;
import com.carelink.inpatient.application.bed.BedModels.BedCandidate;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendation;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendationRequest;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.interfaces.rest.PageResult;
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
    private final BedMapper bedMapper;
    private final RoomMapper roomMapper;
    private final WardMapper wardMapper;
    private final RoomTypeMapper roomTypeMapper;
    private final CareLevelMapper careLevelMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final InpatientApplicationMapper applicationMapper;
    private final PatientPort patientPort;
    private final AiRecommendationMapper recommendationMapper;
    private final SqlSession sqlSession;

    public BedRecommendationQueryService(
            BedDomainSupport support,
            TemporaryBedService temporaryBedService,
            IdempotencyGuard idempotencyGuard
    ) {
        this.support = support;
        this.temporaryBedService = temporaryBedService;
        this.idempotencyGuard = idempotencyGuard;
        this.bedMapper = support.bedMapper;
        this.roomMapper = support.roomMapper;
        this.wardMapper = support.wardMapper;
        this.roomTypeMapper = support.roomTypeMapper;
        this.careLevelMapper = support.careLevelMapper;
        this.encounterMapper = support.encounterMapper;
        this.applicationMapper = support.applicationMapper;
        this.patientPort = support.patientPort;
        this.recommendationMapper = support.recommendationMapper;
        this.sqlSession = support.sqlSession;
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
        ActorContext.requireStaff();
        if (page < 1 || size < 1 || size > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须满足 page>=1 且 1<=size<=100");
        }
        Long department = BedDomainSupport.optionalId(departmentId, "科室编号");
        Long ward = BedDomainSupport.optionalId(wardId, "病区编号");
        Long roomType = BedDomainSupport.optionalId(roomTypeId, "房型编号");
        requireActiveCareLevel(BedDomainSupport.optionalId(careLevelId, "护理级别编号"));
        List<BedView> matched = new ArrayList<>();
        for (BedEntity bed : availableBeds(department, ward, roomType, Boolean.TRUE.equals(isolationRequired))) {
            matched.add(toBed(bed));
        }
        matched.sort(Comparator.comparing(BedView::bedCode, NaturalOrder.comparator())
                .thenComparing(BedView::bedId, Comparator.nullsLast(String::compareTo)));
        int from = (page - 1) * size;
        List<BedView> pageItems = from >= matched.size() ? List.of() : matched.subList(from, Math.min(from + size, matched.size()));
        return PageResult.of(pageItems, page, size, matched.size());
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
        List<WardEntity> wards = wardMapper.selectList(new LambdaQueryWrapper<WardEntity>()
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

    private List<BedEntity> availableBeds(Long departmentId, Long wardId, Long roomTypeId, boolean isolationRequired) {
        List<WardEntity> wards = wardMapper.selectList(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getStatus, "ACTIVE")
                .eq(departmentId != null, WardEntity::getDepartmentId, departmentId)
                .eq(wardId != null, WardEntity::getId, wardId));
        if (wards.isEmpty()) {
            return List.of();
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
            return List.of();
        }
        List<BedEntity> beds = bedMapper.selectList(new LambdaQueryWrapper<BedEntity>()
                .in(BedEntity::getRoomId, roomById.keySet())
                .eq(BedEntity::getStatus, "AVAILABLE")
                .isNull(BedEntity::getArchivedAt));
        List<BedEntity> open = new ArrayList<>();
        for (BedEntity bed : beds) {
            if (!BedDomainSupport.flag(bed.getLocked())) {
                open.add(bed);
            }
        }
        return open;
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
        List<DraftBed> drafts = new ArrayList<>();
        for (BedEntity bed : availableBeds(context.departmentId(), null, null, false)) {
            RoomEntity room = roomMapper.selectById(bed.getRoomId());
            WardEntity ward = room == null ? null : wardMapper.selectById(room.getWardId());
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
            RoomTypeEntity type = room.getRoomTypeId() == null ? null : roomTypeMapper.selectById(room.getRoomTypeId());
            drafts.add(scoreOne(context, bed, room, type, preferredType, preferCost));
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
            Long preferredType,
            boolean preferCost
    ) {
        DraftBed draft = new DraftBed(bed, room, type);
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

    private String applicationGender(InpatientApplicationEntity application) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                BedDomainSupport.text(application.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_APPLICATION,
                        null,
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

    private BedView toBed(BedEntity bed) {
        RoomEntity room = bed.getRoomId() == null ? null : roomMapper.selectById(bed.getRoomId());
        RoomTypeEntity type = room == null || room.getRoomTypeId() == null ? null : roomTypeMapper.selectById(room.getRoomTypeId());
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

    private String wardNameOf(Long wardId) {
        if (wardId == null) {
            return null;
        }
        try {
            WardEntity ward = wardMapper.selectById(wardId);
            return ward == null ? null : ward.getWardName();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private final class DraftBed {
        private final BedEntity bed;
        private final RoomEntity room;
        private final RoomTypeEntity type;
        private int score;
        private final List<String> reasons = new ArrayList<>();
        private final List<String> hard = new ArrayList<>();

        private DraftBed(BedEntity bed, RoomEntity room, RoomTypeEntity type) {
            this.bed = bed;
            this.room = room;
            this.type = type;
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
                    wardNameOf(bed.getWardId())
            );
        }
    }

    Map<Long, String> occupantGenderByRoom(Long currentEncounterId) {
        List<BedEntity> occupied = bedMapper.selectList(new LambdaQueryWrapper<BedEntity>()
                .isNotNull(BedEntity::getCurrentEncounterId)
                .ne(currentEncounterId != null, BedEntity::getCurrentEncounterId, currentEncounterId));
        Map<Long, String> genders = new HashMap<>();
        Map<Long, String> patientGender = new HashMap<>();
        for (BedEntity bed : occupied) {
            InpatientEncounterEntity encounter = encounterMapper.selectById(bed.getCurrentEncounterId());
            if (encounter == null || !BedDomainSupport.OCCUPANT_STATUS.contains(encounter.getStatus()) || bed.getRoomId() == null) {
                continue;
            }
            String gender = patientGender.computeIfAbsent(encounter.getPatientId(), id -> {
                PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                        BedDomainSupport.text(id),
                        new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, BedDomainSupport.text(encounter.getId()), null)
                );
                return basic == null ? null : basic.gender();
            });
            if (gender != null) {
                genders.putIfAbsent(bed.getRoomId(), gender);
            }
        }
        return genders;
    }


    boolean genderAllows(String patientGender, RoomEntity room, Map<Long, String> occupantGender) {
        String restriction = room.getGenderRestriction();
        if ("M".equals(patientGender) && "FEMALE".equals(restriction)) {
            return false;
        }
        if ("F".equals(patientGender) && "MALE".equals(restriction)) {
            return false;
        }
        if (restriction != null && !"MIXED".equals(restriction)) {
            String occupant = occupantGender.get(room.getId());
            if (occupant != null && patientGender != null && !patientGender.equals(occupant)
                    && ("M".equals(patientGender) || "F".equals(patientGender))
                    && ("M".equals(occupant) || "F".equals(occupant))) {
                return false;
            }
        }
        return true;
    }


    boolean isolationRoom(WardEntity ward, RoomEntity room, String isolationType) {
        if (ward == null || ward.getIsolationSupported() == null || ward.getIsolationSupported() == 0) {
            return false;
        }
        if (room.getIsolationLevel() == null || "NONE".equals(room.getIsolationLevel())) {
            return false;
        }
        return isolationType == null || isolationType.isBlank() || isolationType.equals(room.getIsolationLevel());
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
