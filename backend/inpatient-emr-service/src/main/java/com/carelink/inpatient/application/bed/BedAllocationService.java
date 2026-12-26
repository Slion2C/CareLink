package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.bed.BedModels.BedAssignmentRequest;
import com.carelink.inpatient.application.bed.BedModels.BedCandidate;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendation;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendationRequest;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.application.bed.BedModels.TemporaryBedRequest;
import com.carelink.inpatient.application.admission.AdmissionModels.TemporaryBedOptions;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.common.NaturalOrder;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.interfaces.rest.PageResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

@Service
public class BedAllocationService {

    static final String TYPE_BED = "BED_ASSIGNMENT";
    private static final Set<String> OPEN_ENCOUNTER = Set.of("PRE_ADMISSION", "IN_HOSPITAL");
    private static final Set<String> OCCUPANT_STATUS = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");
    private static final Set<String> HELD_ASSIGNMENT = Set.of("RESERVED", "ACTIVE");
    private static final Set<String> ASSIGNMENT_TYPES = Set.of("ADMISSION", "TRANSFER", "ADD_BED");
    private static final Set<String> ISOLATION_LEVELS = Set.of("NONE", "CONTACT", "DROPLET", "AIRBORNE");
    private static final Set<String> UNAVAILABLE = Set.of("DISABLED", "MAINTENANCE", "CLEANING");
    private static final String APPROVAL_LEVEL_SECONDARY = "SECONDARY_REVIEW";
    private static final DurationHolder RECOMMENDATION_TTL = new DurationHolder(30);

    private final BedMapper bedMapper;
    private final RoomMapper roomMapper;
    private final WardMapper wardMapper;
    private final RoomTypeMapper roomTypeMapper;
    private final CareLevelMapper careLevelMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final BedAssignmentMapper assignmentMapper;
    private final AiRecommendationMapper recommendationMapper;
    private final PatientPort patientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final BedProperties bedProperties;
    private final InpatientApplicationMapper applicationMapper;

    public BedAllocationService(
            BedMapper bedMapper,
            RoomMapper roomMapper,
            WardMapper wardMapper,
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            InpatientEncounterMapper encounterMapper,
            BedAssignmentMapper assignmentMapper,
            AiRecommendationMapper recommendationMapper,
            PatientPort patientPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            BedProperties bedProperties,
            InpatientApplicationMapper applicationMapper
    ) {
        this.bedMapper = bedMapper;
        this.roomMapper = roomMapper;
        this.wardMapper = wardMapper;
        this.roomTypeMapper = roomTypeMapper;
        this.careLevelMapper = careLevelMapper;
        this.encounterMapper = encounterMapper;
        this.assignmentMapper = assignmentMapper;
        this.recommendationMapper = recommendationMapper;
        this.patientPort = patientPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.bedProperties = bedProperties;
        this.applicationMapper = applicationMapper;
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
        Long department = optionalId(departmentId, "科室编号");
        Long ward = optionalId(wardId, "病区编号");
        Long roomType = optionalId(roomTypeId, "房型编号");
        requireActiveCareLevel(optionalId(careLevelId, "护理级别编号"));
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
        long id = requiredId(encounterId, "住院记录编号");
        BedRecommendationRequest safe = command == null
                ? new BedRecommendationRequest(null, null, null, null, null, null)
                : command;
        validateRecommendation(safe);
        return idempotencyGuard.execute(actor.userId(), "C-04:" + id, idempotencyKey, canonical(safe), () -> {
            InpatientEncounterEntity encounter = requireOpenEncounter(id);
            String gender = patientGender(encounter);
            requireActiveCareLevel(optionalId(safe.careLevelId(), "护理级别编号"));
            Long preferredType = optionalId(safe.roomTypePreferenceId(), "房型编号");
            requireActiveRoomType(preferredType);
            ScoreContext context = new ScoreContext(
                    encounter.getAdmittingDepartmentId(), gender, encounter.getId(), encounter.getWardId());
            // D-04：隔离需求以入院申请事实为准，客户端传 false 不能降级硬约束。
            InpatientApplicationEntity application = applicationOf(encounter);
            boolean isolationRequired = Boolean.TRUE.equals(safe.isolationRequired())
                    || (application != null && flag(application.getIsolationRequired()));
            String isolationType = application != null && flag(application.getIsolationRequired())
                    && application.getIsolationType() != null && !application.getIsolationType().isBlank()
                    ? application.getIsolationType() : safe.isolationType();
            List<BedCandidate> candidates = scoreBeds(
                    context,
                    isolationRequired,
                    isolationType,
                    Boolean.TRUE.equals(safe.preferCostEfficient()),
                    preferredType);
            Ranked ranked = new Ranked(candidates, "RULE", null, null, new BigDecimal("0.550"));
            return write(() -> storeRecommendation(actor, encounter, safe, ranked));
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
        Long preferred = optionalId(roomTypePreferenceId, "房型编号");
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
                flag(application.getIsolationRequired()),
                application.getIsolationType(),
                Boolean.TRUE.equals(preferCostEfficient),
                effectivePreferred);
        Ranked ranked = new Ranked(candidates, "RULE", null, null, new BigDecimal("0.550"));
        return write(() -> storeApplicationRecommendation(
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
        int limit = tempBedLimit();
        boolean hasCapacity = false;
        for (WardEntity ward : wards) {
            boolean wardHasRoom = rooms.stream().anyMatch(room -> Objects.equals(room.getWardId(), ward.getId()));
            if (wardHasRoom && tempBedCount(ward.getId()) < limit) {
                hasCapacity = true;
                break;
            }
        }
        return new TemporaryBedOptions(true, !hasCapacity);
    }

    /** D-02 床位写：护士长只能操作本病区床位（主任不受限）。 */
    private void assertNurseWardScope(AuthenticatedActor actor, Long wardId) {
        String wardCode = null;
        Long wardDepartmentId = null;
        if (wardId != null) {
            WardEntity ward = wardMapper.selectById(wardId);
            if (ward != null) {
                wardCode = ward.getWardCode();
                wardDepartmentId = ward.getDepartmentId();
            }
        }
        ClinicalAccess.assertNurseWardScope(actor, wardId, wardCode, wardDepartmentId);
    }

    public BedAssignment assign(String encounterId, String idempotencyKey, BedAssignmentRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = requiredId(encounterId, "住院记录编号");
        if (command == null || command.bedId() == null || command.bedId().isBlank()) {
            throw new DomainExceptions.ValidationException("床位编号不能为空");
        }
        String assignmentType = command.assignmentType() == null || command.assignmentType().isBlank()
                ? "ADMISSION"
                : oneOf(command.assignmentType(), ASSIGNMENT_TYPES, "分配类型");
        String reason = optionalReason(command.reason());
        optionalVersion(command.version());
        long bedId = requiredId(command.bedId(), "床位编号");
        Long recommendationId = optionalId(command.recommendationId(), "推荐编号");
        return idempotencyGuard.execute(actor.userId(), "C-05:" + id, idempotencyKey, canonical(command), () -> {
            BedEntity targetBed = bedMapper.selectById(bedId);
            if (targetBed != null) {
                assertNurseWardScope(actor, targetBed.getWardId());
            }
            AssignPlan plan = prepareAssign(actor, id, bedId, assignmentType, reason, recommendationId, command.version());
            return write(() -> assignInTransaction(plan));
        });
    }

    public BedAssignment release(String assignmentId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = requiredId(assignmentId, "床位分配编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("原因不能为空");
        }
        String reason = requiredReason(command.reason());
        optionalVersion(command.version());
        String expected = optional(command.expectedStatus());
        return idempotencyGuard.execute(actor.userId(), "C-06:" + id, idempotencyKey, canonical(command), () -> {
            BedAssignmentEntity assignment = requireAssignment(id);
            assertNurseWardScope(actor, assignment.getWardId());
            if (expected != null && !expected.equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("床位分配状态与预期不一致");
            }
            requireOptionalVersion(assignment.getVersion(), command.version());
            if (!HELD_ASSIGNMENT.contains(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有预留或占用中的床位分配可以释放");
            }
            Long actorId = requireActorId(actor);
            return write(() -> releaseInTransaction(id, reason, actorId, command.version()));
        });
    }

    public BedView createTemporaryBed(String wardId, String idempotencyKey, TemporaryBedRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = requiredId(wardId, "病区编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long roomId = requiredId(command.roomId(), "病房编号");
        String bedCode = required(command.bedCode(), "床位号");
        if (bedCode.length() > 16) {
            throw new DomainExceptions.ValidationException("床位号不能超过 16 字");
        }
        String reason = requiredReason(command.reason());
        parseOptionalDate(command.expectedReleaseDate());
        // 临时床日费（问题 5）：此前只校验不落库，计费只能取房型标准价。
        // 为空表示未单独定价，计费回退所在病房房型标准床日费（见 BedModels.TemporaryBedFee）。
        BigDecimal dailyFee = optionalMoney(command.dailyFee(), "日费用");
        boolean chief = actor.hasRole(RoleCode.CHIEF);
        return idempotencyGuard.execute(actor.userId(), "C-07:" + id, idempotencyKey, canonical(command), () -> {
            WardEntity ward = requireActiveWard(id);
            assertNurseWardScope(actor, ward.getId());
            RoomEntity room = requireRoomOfWard(roomId, ward);
            int limit = tempBedLimit();
            if (tempBedCount(id) >= limit && !chief) {
                throw new DomainExceptions.AccessDeniedForResourceException("已达病区临时加床上限，只有主任医师可以继续加床");
            }
            Long actorId = requireActorId(actor);
            return write(() -> createTemporaryInTransaction(
                    ward.getId(), room, bedCode, reason, dailyFee, chief, actorId, limit));
        });
    }

    private void validateRecommendation(BedRecommendationRequest command) {
        optionalId(command.careLevelId(), "护理级别编号");
        optionalId(command.roomTypePreferenceId(), "房型编号");
        if (command.isolationType() != null && !command.isolationType().isBlank()) {
            oneOf(command.isolationType(), ISOLATION_LEVELS, "隔离类型");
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
            if (!flag(bed.getLocked())) {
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
                flag(bed.getAddedBed()), bed.getRemark(), type == null ? null : type.getDailyFee());
        if (preferCost && effectiveFee != null) {
            int fee = effectiveFee.setScale(0, RoundingMode.HALF_UP).intValue();
            draft.score += Math.max(0, 500 - Math.min(fee, 500));
            draft.reasons.add("费用优先");
        }
        if (!flag(bed.getAddedBed())) {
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
        LocalDateTime now = utcNow();
        Long actorId = actorId(actor);
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setEncounterId(encounter.getId());
        entity.setRecommendationType(TYPE_BED);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(json(request));
        entity.setCandidatesJson(json(ranked.candidates));
        entity.setRecommendedJson(ranked.candidates.isEmpty() ? "{}" : json(ranked.candidates.get(0)));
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
        LocalDateTime now = utcNow();
        Long actorId = actorId(ActorContext.requireStaff());
        Map<String, Object> input = new java.util.LinkedHashMap<>();
        input.put("applicationId", text(application.getId()));
        input.put("departmentId", text(application.getTargetDepartmentId()));
        input.put("roomTypePreferenceId", text(preferredType));
        input.put("preferCostEfficient", Boolean.TRUE.equals(preferCostEfficient));
        input.put("isolationRequired", flag(application.getIsolationRequired()));
        if (application.getIsolationType() != null) {
            input.put("isolationType", application.getIsolationType());
        }
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setApplicationId(application.getId());
        entity.setEncounterId(null);
        entity.setRecommendationType(TYPE_BED);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(json(input));
        entity.setCandidatesJson(json(ranked.candidates));
        entity.setRecommendedJson(ranked.candidates.isEmpty() ? "{}" : json(ranked.candidates.get(0)));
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
                text(shown.getId()),
                null,
                shown.getEngine(),
                ranked.candidates,
                utc(shown.getExpiresAt()),
                shown.getConfidence(),
                utc(shown.getCreatedAt() == null ? now : shown.getCreatedAt())
        );
    }

    private AssignPlan prepareAssign(
            AuthenticatedActor actor,
            long encounterId,
            long bedId,
            String assignmentType,
            String reason,
            Long recommendationId,
            Long version
    ) {
        InpatientEncounterEntity encounter = requireOpenEncounter(encounterId);
        requireOptionalVersion(encounter.getVersion(), version);
        BedEntity bed = requireBed(bedId);
        WardEntity ward = requireWard(bed.getWardId());
        RoomEntity room = requireRoom(bed.getRoomId());
        if (!"ACTIVE".equals(ward.getStatus()) || !"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("床位所属病区或病房未启用");
        }
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        if (!bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        String gender = patientGender(encounter);
        if (!genderAllows(gender, room, occupantGenderByRoom(encounterId))) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
        requireIsolation(encounter, ward, room);
        if (holdsBed(encounterId) && !"TRANSFER".equals(assignmentType)) {
            throw new DomainExceptions.StateConflictException("患者已有预留或占用床位，转床请使用 TRANSFER");
        }
        boolean overflow = overflowBed(bed);
        if (overflow && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        if (recommendationId != null) {
            requireUsableRecommendation(recommendationId, encounterId, TYPE_BED);
        }
        requireActorId(actor);
        return new AssignPlan(actor.userId(), encounterId, bedId, assignmentType, reason, recommendationId, overflow, version);
    }

    private BedAssignment assignInTransaction(AssignPlan plan) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterMapper.selectById(plan.encounterId);
        if (preview == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        BedEntity previewBed = bedMapper.selectById(plan.bedId);
        if (previewBed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        lockWardThenEncounter(wardIds(preview, previewBed, heldAssignments(plan.encounterId)), plan.encounterId);
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = requireOpenEncounter(plan.encounterId);
        requireOptionalVersion(encounter.getVersion(), plan.version);
        BedEntity bed = requireBed(plan.bedId);
        if (!bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        requirePlacementStillOpen(encounter, bed);
        boolean overflow = overflowBed(bed);
        boolean chief = plan.actorUserId != null && chiefActor();
        if (overflow && !chief) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        Long actorId = requireActorId(ActorContext.requireStaff());
        LocalDateTime now = utcNow();
        List<BedAssignmentEntity> held = heldAssignments(plan.encounterId);
        if (!held.isEmpty() && !"TRANSFER".equals(plan.assignmentType)) {
            throw new DomainExceptions.StateConflictException("患者已有预留或占用床位，转床请使用 TRANSFER");
        }
        if ("TRANSFER".equals(plan.assignmentType)) {
            for (BedAssignmentEntity previous : held) {
                releaseHeldBed(previous, actorId, now, "转床释放原床位");
            }
            sqlSession.clearCache();
            encounter = requireOpenEncounter(plan.encounterId);
            bed = requireBed(plan.bedId);
            if (!bedFree(bed)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            requirePlacementStillOpen(encounter, bed);
        }
        String nextStatus = "IN_HOSPITAL".equals(encounter.getStatus()) ? "OCCUPIED" : "RESERVED";
        bed.setStatus(nextStatus);
        bed.setCurrentEncounterId(encounter.getId());
        bed.setUpdatedBy(actorId);
        occupyBed(bed);
        BedAssignmentEntity assignment = new BedAssignmentEntity();
        assignment.setVersion(0);
        assignment.setEncounterId(encounter.getId());
        assignment.setBedId(bed.getId());
        assignment.setWardId(bed.getWardId());
        assignment.setRoomId(bed.getRoomId());
        assignment.setAssignmentType(plan.assignmentType);
        assignment.setReason(plan.reason);
        assignment.setRecommendationId(plan.recommendationId);
        assignment.setAssignedBy(actorId);
        assignment.setCreatedBy(actorId);
        assignment.setUpdatedBy(actorId);
        if ("IN_HOSPITAL".equals(encounter.getStatus())) {
            assignment.setStatus("ACTIVE");
            assignment.setStartedAt(now);
        } else {
            assignment.setStatus("RESERVED");
            assignment.setReservedAt(now);
        }
        if (overflow) {
            assignment.setApprovalLevel(APPROVAL_LEVEL_SECONDARY);
            assignment.setSecondaryApprovedBy(actorId);
            assignment.setSecondaryApprovedAt(now);
        } else {
            assignment.setApprovalLevel("HEAD_NURSE");
        }
        insertAssignment(assignment);
        replaceEncounterBed(encounter, bed.getWardId(), bed.getRoomId(), bed.getId(), actorId, now);
        markApplicationBedReady(encounter, actorId, now);
        if (plan.recommendationId != null) {
            acceptRecommendation(plan.recommendationId, encounter.getId(), TYPE_BED, assignment.getId(), actorId, now);
        }
        sqlSession.clearCache();
        BedAssignmentEntity stored = assignmentMapper.selectById(assignment.getId());
        return toAssignment(stored == null ? assignment : stored);
    }

    /** D-11 待床位申请分到床后 WAIT_BED → ACCEPTED（待正式入院，入院时写 ADMITTED）。 */
    private void markApplicationBedReady(InpatientEncounterEntity encounter, Long actorId, LocalDateTime now) {
        if (applicationMapper == null || encounter.getApplicationId() == null
                || !"PRE_ADMISSION".equals(encounter.getStatus())) {
            return;
        }
        sqlSession.clearCache();
        InpatientApplicationEntity application = applicationMapper.selectById(encounter.getApplicationId());
        if (application == null || !"WAIT_BED".equals(application.getStatus())) {
            return;
        }
        application.setStatus("ACCEPTED");
        application.setUpdatedBy(actorId);
        application.setUpdatedAt(now);
        if (applicationMapper.updateById(application) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院申请已被并发修改，请刷新后重试");
        }
    }

    /**
     * 入院接收事务内预留床位：锁定病区→encounter 后复核空床/性别/病区科室/超限加床权限，
     * 更新 bed=RESERVED/current_encounter_id、写 bed_assignment(RESERVED, ADMISSION, recommendation_id)、
     * 回填 encounter ward/room/bed，并把申请级推荐（encounter_id=null && application_id=id）标记 ACCEPTED。
     */
    public BedAssignment reserveForApplication(
            long encounterId,
            long bedId,
            String bedRecommendationId,
            long applicationId,
            String reason
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        Long recommendationId = optionalId(bedRecommendationId, "床位推荐编号");
        String safeReason = optionalReason(reason);
        Long actorId = requireActorId(actor);
        return write(() -> {
            sqlSession.clearCache();
            InpatientEncounterEntity preview = encounterMapper.selectById(encounterId);
            if (preview == null) {
                throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
            }
            BedEntity previewBed = bedMapper.selectById(bedId);
            if (previewBed == null) {
                throw new DomainExceptions.ResourceNotFoundException("床位不存在");
            }
            assertNurseWardScope(actor, previewBed.getWardId());
            lockWardThenEncounter(wardIds(preview, previewBed, heldAssignments(encounterId)), encounterId);
            sqlSession.clearCache();
            InpatientEncounterEntity encounter = requireOpenEncounter(encounterId);
            BedEntity bed = requireBed(bedId);
            if (!bedFree(bed)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            requirePlacementStillOpen(encounter, bed);
            // 接收预留再按传入申请复核隔离（encounter 尚未回填 applicationId 时也不漏检）。
            InpatientApplicationEntity reserveApplication = applicationMapper == null
                    ? null : applicationMapper.selectById(applicationId);
            if (reserveApplication != null && flag(reserveApplication.getIsolationRequired())
                    && !isolationRoom(requireWard(bed.getWardId()), requireRoom(bed.getRoomId()),
                            reserveApplication.getIsolationType())) {
                throw new DomainExceptions.StateConflictException(
                        "床位不满足患者隔离约束：需隔离病房（隔离类型与申请一致），接收预留不能绕过");
            }
            boolean overflow = overflowBed(bed);
            if (overflow && !ActorContext.requireStaff().hasRole(RoleCode.CHIEF)) {
                throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
            }
            if (recommendationId != null) {
                requireUsableApplicationRecommendation(recommendationId, applicationId, TYPE_BED);
            }
            LocalDateTime now = utcNow();
            List<BedAssignmentEntity> held = heldAssignments(encounterId);
            if (!held.isEmpty()) {
                throw new DomainExceptions.StateConflictException("患者已有预留或占用床位，转床请使用 TRANSFER");
            }
            bed.setStatus("RESERVED");
            bed.setCurrentEncounterId(encounter.getId());
            bed.setUpdatedBy(actorId);
            occupyBed(bed);
            BedAssignmentEntity assignment = new BedAssignmentEntity();
            assignment.setVersion(0);
            assignment.setEncounterId(encounter.getId());
            assignment.setBedId(bed.getId());
            assignment.setWardId(bed.getWardId());
            assignment.setRoomId(bed.getRoomId());
            assignment.setAssignmentType("ADMISSION");
            assignment.setReason(safeReason);
            assignment.setRecommendationId(recommendationId);
            assignment.setAssignedBy(actorId);
            assignment.setCreatedBy(actorId);
            assignment.setUpdatedBy(actorId);
            assignment.setStatus("RESERVED");
            assignment.setReservedAt(now);
            if (overflow) {
                assignment.setApprovalLevel(APPROVAL_LEVEL_SECONDARY);
                assignment.setSecondaryApprovedBy(actorId);
                assignment.setSecondaryApprovedAt(now);
            } else {
                assignment.setApprovalLevel("HEAD_NURSE");
            }
            insertAssignment(assignment);
            replaceEncounterBed(encounter, bed.getWardId(), bed.getRoomId(), bed.getId(), actorId, now);
            if (recommendationId != null) {
                acceptApplicationRecommendation(
                        recommendationId, applicationId, TYPE_BED, assignment.getId(), actorId, now);
            }
            sqlSession.clearCache();
            BedAssignmentEntity stored = assignmentMapper.selectById(assignment.getId());
            return toAssignment(stored == null ? assignment : stored);
        });
    }

    /** 取消已接收申请时释放该 PRE_ADMISSION encounter 持有的预留床位；与取消在同一外层事务内。 */
    public void releaseForCancelledEncounter(long encounterId, Long actorId, String reason) {
        write(() -> {
            sqlSession.clearCache();
            List<BedAssignmentEntity> heldPreview = heldAssignments(encounterId);
            if (heldPreview.isEmpty()) {
                return Boolean.TRUE;
            }
            InpatientEncounterEntity previewEncounter = encounterMapper.selectById(encounterId);
            BedEntity firstBed = heldPreview.get(0).getBedId() == null
                    ? null : bedMapper.selectById(heldPreview.get(0).getBedId());
            if (previewEncounter != null) {
                lockWardThenEncounter(wardIds(previewEncounter, firstBed, heldPreview), encounterId);
            } else {
                lockWards(wardIds(null, firstBed, heldPreview));
            }
            sqlSession.clearCache();
            List<BedAssignmentEntity> held = heldAssignments(encounterId);
            LocalDateTime now = utcNow();
            String safeReason = reason == null || reason.isBlank() ? "取消入院申请释放预留床位" : reason;
            for (BedAssignmentEntity assignment : held) {
                releaseHeldBed(assignment, actorId, now, safeReason);
            }
            return Boolean.TRUE;
        });
    }

    private void acceptApplicationRecommendation(
            long recommendationId,
            long applicationId,
            String type,
            long resultId,
            Long actorId,
            LocalDateTime now
    ) {
        sqlSession.clearCache();
        AiRecommendationEntity recommendation = requireUsableApplicationRecommendation(recommendationId, applicationId, type);
        recommendation.setStatus("ACCEPTED");
        recommendation.setAcceptedResultId(resultId);
        recommendation.setAcceptedBy(actorId);
        recommendation.setAcceptedAt(now);
        recommendation.setUpdatedBy(actorId);
        int rows = recommendationMapper.updateById(recommendation);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("推荐已被并发修改，请刷新后重试");
        }
    }

    private AiRecommendationEntity requireUsableApplicationRecommendation(long id, long applicationId, String type) {
        sqlSession.clearCache();
        AiRecommendationEntity entity = recommendationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("推荐不存在");
        }
        if (entity.getEncounterId() != null
                || !Objects.equals(entity.getApplicationId(), applicationId)
                || !type.equals(entity.getRecommendationType())) {
            throw new DomainExceptions.StateConflictException("推荐不属于当前申请");
        }
        if (!"GENERATED".equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException("推荐不可采纳");
        }
        if (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(utcNow())) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }

    private BedAssignment releaseInTransaction(long assignmentId, String reason, Long actorId, Long version) {
        sqlSession.clearCache();
        BedAssignmentEntity preview = requireAssignment(assignmentId);
        InpatientEncounterEntity previewEncounter = preview.getEncounterId() == null
                ? null : encounterMapper.selectById(preview.getEncounterId());
        BedEntity previewBed = preview.getBedId() == null ? null : bedMapper.selectById(preview.getBedId());
        if (previewEncounter != null) {
            lockWardThenEncounter(wardIds(previewEncounter, previewBed, List.of(preview)), previewEncounter.getId());
        } else {
            lockWards(wardIds(null, previewBed, List.of(preview)));
        }
        sqlSession.clearCache();
        BedAssignmentEntity assignment = requireAssignment(assignmentId);
        requireOptionalVersion(assignment.getVersion(), version);
        if (!HELD_ASSIGNMENT.contains(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有预留或占用中的床位分配可以释放");
        }
        LocalDateTime now = utcNow();
        releaseHeldBed(assignment, actorId, now, reason);
        sqlSession.clearCache();
        BedAssignmentEntity stored = assignmentMapper.selectById(assignmentId);
        return toAssignment(stored == null ? assignment : stored);
    }

    private void releaseHeldBed(BedAssignmentEntity assignment, Long actorId, LocalDateTime now, String reason) {
        BedEntity bed = assignment.getBedId() == null ? null : bedMapper.selectById(assignment.getBedId());
        assignment.setStatus("RELEASED");
        assignment.setEndedAt(now);
        assignment.setEndedBy(actorId);
        assignment.setReason(reason);
        assignment.setUpdatedBy(actorId);
        int rows = assignmentMapper.updateById(assignment);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试");
        }
        if (bed != null) {
            String next;
            LocalDateTime cleaningUntil = null;
            if ("OCCUPIED".equals(bed.getStatus())) {
                next = "CLEANING";
                cleaningUntil = now.plusMinutes(30);
            } else if ("RESERVED".equals(bed.getStatus())) {
                next = "AVAILABLE";
            } else {
                next = bed.getStatus();
            }
            clearBedOccupant(bed, next, cleaningUntil, actorId, now);
        }
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = encounterMapper.selectById(assignment.getEncounterId());
        if (encounter != null && Objects.equals(encounter.getBedId(), assignment.getBedId())) {
            clearEncounterBed(encounter, actorId, now);
        }
    }

    private BedView createTemporaryInTransaction(
            long wardId,
            RoomEntity room,
            String bedCode,
            String reason,
            BigDecimal dailyFee,
            boolean chief,
            Long actorId,
            int limit
    ) {
        sqlSession.clearCache();
        WardEntity ward = wardMapper.selectById(wardId);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        if (!"ACTIVE".equals(ward.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        ward.setUpdatedBy(actorId);
        int locked = wardMapper.updateById(ward);
        if (locked != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("病区已被并发修改，请刷新后重试");
        }
        sqlSession.clearCache();
        WardEntity lockedWard = wardMapper.selectById(wardId);
        if (lockedWard == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        if (!"ACTIVE".equals(lockedWard.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        RoomEntity currentRoom = room.getId() == null ? null : roomMapper.selectById(room.getId());
        if (currentRoom == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        if (!Objects.equals(currentRoom.getWardId(), wardId)) {
            throw new DomainExceptions.StateConflictException("病房不属于该病区");
        }
        if (!"ACTIVE".equals(currentRoom.getStatus())) {
            throw new DomainExceptions.StateConflictException("病房未启用");
        }
        int count = tempBedCount(wardId);
        if (count >= limit && !chief) {
            throw new DomainExceptions.AccessDeniedForResourceException("已达病区临时加床上限，只有主任医师可以继续加床");
        }
        boolean overflow = count >= limit;
        BedEntity bed = new BedEntity();
        bed.setVersion(0);
        bed.setWardId(wardId);
        bed.setRoomId(room.getId());
        bed.setBedNo(bedCode);
        bed.setBedType("TEMPORARY");
        bed.setStatus("AVAILABLE");
        bed.setAddedBed(1);
        bed.setLocked(0);
        // 日费标记拼在原因头部再叠加超上限审批前缀，计费/展示按标记取价；
        // dailyFee 为空不写标记，取价回退房型标准价。
        bed.setRemark(BedApprovalMarks.store(
                BedModels.TemporaryBedFee.remarkWithFee(reason, dailyFee), overflow));
        bed.setCreatedBy(actorId);
        bed.setUpdatedBy(actorId);
        try {
            bedMapper.insert(bed);
        } catch (RuntimeException ex) {
            if (isDuplicate(ex)) {
                throw new DomainExceptions.StateConflictException("同一病房床位号已存在");
            }
            throw ex;
        }
        sqlSession.clearCache();
        BedEntity stored = bedMapper.selectById(bed.getId());
        return toBed(stored == null ? bed : stored);
    }

    private boolean overflowBed(BedEntity bed) {
        if (!flag(bed.getAddedBed())) {
            return false;
        }
        return BedApprovalMarks.marked(bed.getRemark()) || tempBedCount(bed.getWardId()) > tempBedLimit();
    }

    private int tempBedCount(long wardId) {
        Long count = bedMapper.selectCount(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getWardId, wardId)
                .eq(BedEntity::getAddedBed, 1)
                .ne(BedEntity::getStatus, "DISABLED")
                .isNull(BedEntity::getArchivedAt));
        return count == null ? 0 : count.intValue();
    }

    private int tempBedLimit() {
        int configured = bedProperties == null ? 2 : bedProperties.getWardTempBedLimit();
        return Math.max(configured, 0);
    }

    private boolean holdsBed(long encounterId) {
        Long count = assignmentMapper.selectCount(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, HELD_ASSIGNMENT));
        return count != null && count > 0;
    }

    private List<BedAssignmentEntity> heldAssignments(long encounterId) {
        return assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, HELD_ASSIGNMENT)
                .orderByDesc(BedAssignmentEntity::getId));
    }

    private Map<Long, String> occupantGenderByRoom(Long currentEncounterId) {
        List<BedEntity> occupied = bedMapper.selectList(new LambdaQueryWrapper<BedEntity>()
                .isNotNull(BedEntity::getCurrentEncounterId)
                .ne(currentEncounterId != null, BedEntity::getCurrentEncounterId, currentEncounterId));
        Map<Long, String> genders = new HashMap<>();
        Map<Long, String> patientGender = new HashMap<>();
        for (BedEntity bed : occupied) {
            InpatientEncounterEntity encounter = encounterMapper.selectById(bed.getCurrentEncounterId());
            if (encounter == null || !OCCUPANT_STATUS.contains(encounter.getStatus()) || bed.getRoomId() == null) {
                continue;
            }
            String gender = patientGender.computeIfAbsent(encounter.getPatientId(), id -> {
                PatientPort.PatientBasic basic = patientPort.getPatientBasic(
                        text(id),
                        new PatientAccessContext(PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, text(encounter.getId()), null)
                );
                return basic == null ? null : basic.gender();
            });
            if (gender != null) {
                genders.putIfAbsent(bed.getRoomId(), gender);
            }
        }
        return genders;
    }

    private boolean genderAllows(String patientGender, RoomEntity room, Map<Long, String> occupantGender) {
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

    private boolean isolationRoom(WardEntity ward, RoomEntity room, String isolationType) {
        if (ward == null || ward.getIsolationSupported() == null || ward.getIsolationSupported() == 0) {
            return false;
        }
        if (room.getIsolationLevel() == null || "NONE".equals(room.getIsolationLevel())) {
            return false;
        }
        return isolationType == null || isolationType.isBlank() || isolationType.equals(room.getIsolationLevel());
    }

    private boolean bedFree(BedEntity bed) {
        return bed != null
                && "AVAILABLE".equals(bed.getStatus())
                && !flag(bed.getLocked())
                && bed.getArchivedAt() == null;
    }

    private String patientGender(InpatientEncounterEntity encounter) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                text(encounter.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                        null,
                        text(encounter.getId()),
                        null
                )
        );
        if (patient == null) {
            throw new DomainExceptions.ResourceNotFoundException("患者不存在");
        }
        return patient.gender();
    }

    private String applicationGender(InpatientApplicationEntity application) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                text(application.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_APPLICATION,
                        null,
                        null,
                        text(application.getSourceRegistrationId())
                )
        );
        if (patient == null) {
            throw new DomainExceptions.ResourceNotFoundException("患者不存在");
        }
        return patient.gender();
    }

    private void occupyBed(BedEntity bed) {
        int rows;
        try {
            rows = bedMapper.updateById(bed);
        } catch (RuntimeException ex) {
            if (isDuplicate(ex)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            throw ex;
        }
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
    }

    private void insertAssignment(BedAssignmentEntity assignment) {
        try {
            assignmentMapper.insert(assignment);
        } catch (RuntimeException ex) {
            if (isDuplicate(ex)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            throw ex;
        }
    }

    private void replaceEncounterBed(
            InpatientEncounterEntity encounter,
            Long wardId,
            Long roomId,
            Long bedId,
            Long actorId,
            LocalDateTime now
    ) {
        // 以目标床为准同步病区/病房/床位与科室，避免跨病区转床后 encounter 科室仍停留在原病区。
        WardEntity ward = wardId == null ? null : wardMapper.selectById(wardId);
        LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getWardId, wardId)
                .set(InpatientEncounterEntity::getRoomId, roomId)
                .set(InpatientEncounterEntity::getBedId, bedId)
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
        if (ward != null && ward.getDepartmentId() != null) {
            update.set(InpatientEncounterEntity::getAdmittingDepartmentId, ward.getDepartmentId());
        }
        int rows = encounterMapper.update(null, update);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    private void clearEncounterBed(InpatientEncounterEntity encounter, Long actorId, LocalDateTime now) {
        int rows = encounterMapper.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1)
                .setSql("bed_id = NULL")
                .setSql("room_id = NULL"));
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    private void clearBedOccupant(BedEntity bed, String status, LocalDateTime cleaningUntil, Long actorId, LocalDateTime now) {
        LambdaUpdateWrapper<BedEntity> update = new LambdaUpdateWrapper<BedEntity>()
                .eq(BedEntity::getId, bed.getId())
                .eq(BedEntity::getVersion, bed.getVersion())
                .set(BedEntity::getStatus, status)
                .set(BedEntity::getUpdatedBy, actorId)
                .set(BedEntity::getUpdatedAt, now)
                .set(BedEntity::getVersion, bed.getVersion() + 1)
                .setSql("current_encounter_id = NULL");
        if (cleaningUntil == null) {
            update.setSql("cleaning_until = NULL");
        } else {
            update.set(BedEntity::getCleaningUntil, cleaningUntil);
        }
        int rows = bedMapper.update(null, update);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被并发修改，请刷新后重试");
        }
    }

    private void acceptRecommendation(
            long recommendationId,
            long encounterId,
            String type,
            long resultId,
            Long actorId,
            LocalDateTime now
    ) {
        sqlSession.clearCache();
        AiRecommendationEntity recommendation = requireUsableRecommendation(recommendationId, encounterId, type);
        recommendation.setStatus("ACCEPTED");
        recommendation.setAcceptedResultId(resultId);
        recommendation.setAcceptedBy(actorId);
        recommendation.setAcceptedAt(now);
        recommendation.setUpdatedBy(actorId);
        int rows = recommendationMapper.updateById(recommendation);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("推荐已被并发修改，请刷新后重试");
        }
    }

    private AiRecommendationEntity requireUsableRecommendation(long id, long encounterId, String type) {
        AiRecommendationEntity entity = recommendationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("推荐不存在");
        }
        if (!Objects.equals(entity.getEncounterId(), encounterId) || !type.equals(entity.getRecommendationType())) {
            throw new DomainExceptions.StateConflictException("推荐不属于当前住院记录");
        }
        if (!"GENERATED".equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException("推荐不可采纳");
        }
        if (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(utcNow())) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }

    private void lockWardThenEncounter(Collection<Long> wardIds, long encounterId) {
        // 并发转床由随后的 encounter 行锁串行化兜底，持有该锁后不再补锁 ward。
        lockWards(wardIds);
        InpatientEncounterEntity encounter = encounterMapper.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounterId)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
    }

    private void lockWards(Collection<Long> wardIds) {
        for (Long wardId : new TreeSet<>(wardIds)) {
            WardEntity ward = wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getId, wardId)
                    .last("FOR UPDATE"));
            if (ward == null) {
                throw new DomainExceptions.ResourceNotFoundException("病区不存在");
            }
        }
    }

    private Set<Long> wardIds(InpatientEncounterEntity encounter, BedEntity bed, List<BedAssignmentEntity> assignments) {
        Set<Long> ids = new TreeSet<>();
        if (encounter != null && encounter.getWardId() != null) {
            ids.add(encounter.getWardId());
        }
        if (bed != null && bed.getWardId() != null) {
            ids.add(bed.getWardId());
        }
        if (assignments == null) {
            return ids;
        }
        for (BedAssignmentEntity assignment : assignments) {
            if (assignment.getWardId() != null) {
                ids.add(assignment.getWardId());
            }
            if (assignment.getBedId() == null) {
                continue;
            }
            BedEntity assignedBed = bedMapper.selectById(assignment.getBedId());
            if (assignedBed != null && assignedBed.getWardId() != null) {
                ids.add(assignedBed.getWardId());
            }
        }
        return ids;
    }

    private InpatientEncounterEntity requireOpenEncounter(long id) {
        InpatientEncounterEntity encounter = requireEncounter(id);
        if (!OPEN_ENCOUNTER.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有待入院或在院记录可以分配床位");
        }
        return encounter;
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private BedEntity requireBed(long id) {
        sqlSession.clearCache();
        BedEntity bed = bedMapper.selectById(id);
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        return bed;
    }

    private WardEntity requireWard(Long id) {
        if (id == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        WardEntity ward = wardMapper.selectById(id);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        return ward;
    }

    private WardEntity requireActiveWard(long id) {
        WardEntity ward = requireWard(id);
        if (!"ACTIVE".equals(ward.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        return ward;
    }

    private RoomEntity requireRoom(Long id) {
        if (id == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        RoomEntity room = roomMapper.selectById(id);
        if (room == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        return room;
    }

    private RoomEntity requireRoomOfWard(long roomId, WardEntity ward) {
        RoomEntity room = requireRoom(roomId);
        if (!Objects.equals(room.getWardId(), ward.getId())) {
            throw new DomainExceptions.StateConflictException("病房不属于该病区");
        }
        if (!"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("病房未启用");
        }
        return room;
    }

    private BedAssignmentEntity requireAssignment(long id) {
        sqlSession.clearCache();
        BedAssignmentEntity assignment = assignmentMapper.selectById(id);
        if (assignment == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位分配不存在");
        }
        return assignment;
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
                text(bed.getId()),
                text(bed.getWardId()),
                text(bed.getRoomId()),
                room == null ? null : room.getRoomNo(),
                bed.getBedNo(),
                bed.getBedType(),
                bed.getStatus(),
                flag(bed.getAddedBed()),
                flag(bed.getLocked()),
                bed.getLockReason(),
                text(bed.getCurrentEncounterId()),
                utc(bed.getCleaningUntil()),
                utc(bed.getArchivedAt()),
                // 临时床展示其定价日费，无标记回退房型标准价（与计费取价一致）。
                BedModels.TemporaryBedFee.resolveDailyFee(
                        flag(bed.getAddedBed()), bed.getRemark(),
                        type == null ? null : type.getDailyFee()),
                unavailableReason(bed)
        );
    }

    private String unavailableReason(BedEntity bed) {
        if (bed.getStatus() == null || !UNAVAILABLE.contains(bed.getStatus())) {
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
                text(entity.getId()),
                text(entity.getEncounterId()),
                entity.getEngine(),
                candidates,
                utc(entity.getExpiresAt()),
                entity.getConfidence(),
                utc(entity.getCreatedAt() == null ? utcNow() : entity.getCreatedAt())
        );
    }

    private BedAssignment toAssignment(BedAssignmentEntity entity) {
        return new BedAssignment(
                text(entity.getId()),
                text(entity.getEncounterId()),
                text(entity.getBedId()),
                text(entity.getWardId()),
                text(entity.getRoomId()),
                entity.getAssignmentType(),
                entity.getStatus(),
                text(entity.getRecommendationId()),
                entity.getApprovalLevel(),
                text(entity.getSecondaryApprovedBy()),
                utc(entity.getSecondaryApprovedAt()),
                entity.getReason(),
                text(entity.getAssignedBy()),
                utc(entity.getReservedAt()),
                utc(entity.getStartedAt()),
                utc(entity.getEndedAt())
        );
    }

    private boolean chiefActor() {
        return ActorContext.requireStaff().hasRole(RoleCode.CHIEF);
    }

    private String json(Object value) {
        JsonNode node = value == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(value);
        String raw = ConfigJson.write(objectMapper, node);
        return raw == null || raw.isBlank() ? "{}" : raw;
    }

    private <T> T write(Supplier<T> action) {
        try {
            T result = transactionTemplate.execute(status -> action.get());
            if (result == null) {
                throw new IllegalStateException("写事务没有返回结果");
            }
            return result;
        } catch (RuntimeException ex) {
            if (isDuplicate(ex) && !(ex instanceof DomainExceptions.DomainException) && !(ex instanceof DomainExceptions.ResourceNotFoundException)
                    && !(ex instanceof DomainExceptions.AccessDeniedForResourceException)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            throw ex;
        }
    }

    private static boolean isDuplicate(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private static boolean flag(Integer value) {
        return value != null && value != 0;
    }

    private static BigDecimal moneyView(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    private static String optional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String oneOf(String value, Set<String> allowed, String label) {
        String text = required(value, label);
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
    }

    private static long requiredId(String raw, String label) {
        String text = required(raw, label);
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    private static Long optionalId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return requiredId(raw, label);
    }

    private static void optionalVersion(Long version) {
        if (version != null && version < 0) {
            throw new DomainExceptions.ValidationException("version 不能为负");
        }
    }

    private static void requireOptionalVersion(Integer current, Long requested) {
        if (requested == null) {
            return;
        }
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, requested)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("资源已被并发修改，请刷新后重试");
        }
    }

    private void requirePlacementStillOpen(InpatientEncounterEntity encounter, BedEntity bed) {
        WardEntity ward = requireWard(bed.getWardId());
        RoomEntity room = requireRoom(bed.getRoomId());
        if (!"ACTIVE".equals(ward.getStatus()) || !"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("床位所属病区或病房未启用");
        }
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        if (!genderAllows(patientGender(encounter), room, occupantGenderByRoom(encounter.getId()))) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
        requireIsolation(encounter, ward, room);
    }

    /**
     * D-04 隔离硬约束：手动分床 / 转床 / 接收预留与推荐共用同一校验——
     * 入院申请标记需隔离时，目标病房必须是支持隔离病区的对应隔离等级病房，
     * 手动选床不能绕过推荐时的隔离筛选。
     */
    private void requireIsolation(InpatientEncounterEntity encounter, WardEntity ward, RoomEntity room) {
        InpatientApplicationEntity application = applicationOf(encounter);
        if (application == null || !flag(application.getIsolationRequired())) {
            return;
        }
        if (!isolationRoom(ward, room, application.getIsolationType())) {
            throw new DomainExceptions.StateConflictException(
                    "床位不满足患者隔离约束：需隔离病房（隔离类型与申请一致），手动分床/转床/预留不能绕过");
        }
    }

    private InpatientApplicationEntity applicationOf(InpatientEncounterEntity encounter) {
        if (encounter == null || encounter.getApplicationId() == null || applicationMapper == null) {
            return null;
        }
        return applicationMapper.selectById(encounter.getApplicationId());
    }

    private static String requiredReason(String raw) {
        String text = required(raw, "原因");
        if (text.length() > 500) {
            throw new DomainExceptions.ValidationException("原因不能超过 500 字");
        }
        return text;
    }

    private static String optionalReason(String raw) {
        String text = optional(raw);
        if (text != null && text.length() > 500) {
            throw new DomainExceptions.ValidationException("原因不能超过 500 字");
        }
        return text;
    }

    private static String limit(String value, int max, String label) {
        String text = optional(value);
        if (text != null && text.length() > max) {
            throw new DomainExceptions.ValidationException(label + "不能超过 " + max + " 字");
        }
        return text;
    }

    private static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            return null;
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Long requireActorId(AuthenticatedActor actor) {
        Long id = actorId(actor);
        if (id == null) {
            throw new DomainExceptions.ValidationException("当前账号不能作为分配人");
        }
        return id;
    }

    private static void parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("预计释放日期格式错误");
        }
    }

    private static BigDecimal optionalMoney(BigDecimal value, String label) {
        if (value == null) {
            return null;
        }
        if (value.compareTo(BigDecimal.ZERO) < 0) {
            throw new DomainExceptions.ValidationException(label + "不能为负");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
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

    private record AssignPlan(
            String actorUserId,
            long encounterId,
            long bedId,
            String assignmentType,
            String reason,
            Long recommendationId,
            boolean overflow,
            Long version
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
                    text(bed.getId()),
                    bed.getBedNo(),
                    text(bed.getRoomId()),
                    room.getRoomNo(),
                    text(bed.getWardId()),
                    type == null ? null : type.getTypeName(),
                    score,
                    List.copyOf(reasons),
                    List.copyOf(hard),
                    // 候选预估日费与计费一致：临时床取其定价，无标记回退标准价。
                    BedModels.TemporaryBedFee.resolveDailyFee(
                            flag(bed.getAddedBed()), bed.getRemark(),
                            type == null ? null : type.getDailyFee()),
                    wardNameOf(bed.getWardId())
            );
        }
    }
}
