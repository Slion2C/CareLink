package com.carelink.inpatient.application.bed;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.admission.AdmissionModels.TemporaryBedOptions;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.bed.BedModels.BedAssignmentRequest;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendation;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendationRequest;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.application.bed.BedModels.TemporaryBedRequest;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

@Service
public class BedAllocationService {

    static final String TYPE_BED = BedDomainSupport.TYPE_BED;
    private static final String APPROVAL_LEVEL_SECONDARY = "SECONDARY_REVIEW";

    private final BedDomainSupport support;
    private final TemporaryBedService temporaryBedService;
    private final BedRecommendationQueryService recommendationQueryService;
    private final IdempotencyGuard idempotencyGuard;
    private final BedMapper bedMapper;
    private final RoomMapper roomMapper;
    private final WardMapper wardMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final BedAssignmentMapper assignmentMapper;
    private final InpatientApplicationMapper applicationMapper;
    private final SqlSession sqlSession;

    @Autowired
    public BedAllocationService(
            BedDomainSupport support,
            TemporaryBedService temporaryBedService,
            BedRecommendationQueryService recommendationQueryService,
            IdempotencyGuard idempotencyGuard
    ) {
        this.support = support;
        this.temporaryBedService = temporaryBedService;
        this.recommendationQueryService = recommendationQueryService;
        this.idempotencyGuard = idempotencyGuard;
        this.bedMapper = support.bedMapper;
        this.roomMapper = support.roomMapper;
        this.wardMapper = support.wardMapper;
        this.encounterMapper = support.encounterMapper;
        this.assignmentMapper = support.assignmentMapper;
        this.applicationMapper = support.applicationMapper;
        this.sqlSession = support.sqlSession;
    }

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
        this(assemble(new BedDomainSupport(
                bedMapper, roomMapper, wardMapper, roomTypeMapper, careLevelMapper,
                encounterMapper, assignmentMapper, recommendationMapper, patientPort,
                objectMapper, sqlSession, clock, transactionManager, bedProperties, applicationMapper
        ), idempotencyGuard));
    }

    private static Components assemble(BedDomainSupport support, IdempotencyGuard idempotencyGuard) {
        TemporaryBedService temporaryBedService = new TemporaryBedService(support, idempotencyGuard);
        return new Components(
                support,
                temporaryBedService,
                new BedRecommendationQueryService(support, temporaryBedService, idempotencyGuard),
                idempotencyGuard);
    }

    private BedAllocationService(Components components) {
        this(components.support, components.temporaryBedService,
                components.recommendationQueryService, components.idempotencyGuard);
    }

    private record Components(
            BedDomainSupport support,
            TemporaryBedService temporaryBedService,
            BedRecommendationQueryService recommendationQueryService,
            IdempotencyGuard idempotencyGuard
    ) {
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
        return recommendationQueryService.availability(
                departmentId, wardId, roomTypeId, careLevelId, isolationRequired, page, size);
    }

    public BedRecommendation recommend(String encounterId, String idempotencyKey, BedRecommendationRequest command) {
        return recommendationQueryService.recommend(encounterId, idempotencyKey, command);
    }

    public BedRecommendation recommendForApplication(
            InpatientApplicationEntity application,
            String roomTypePreferenceId,
            Boolean preferCostEfficient
    ) {
        return recommendationQueryService.recommendForApplication(
                application, roomTypePreferenceId, preferCostEfficient);
    }

    public TemporaryBedOptions temporaryBedOptions(Long departmentId) {
        return recommendationQueryService.temporaryBedOptions(departmentId);
    }

    public BedView createTemporaryBed(String wardId, String idempotencyKey, TemporaryBedRequest command) {
        return temporaryBedService.createTemporaryBed(wardId, idempotencyKey, command);
    }

    public BedAssignment assign(String encounterId, String idempotencyKey, BedAssignmentRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = BedDomainSupport.requiredId(encounterId, "住院记录编号");
        if (command == null || command.bedId() == null || command.bedId().isBlank()) {
            throw new DomainExceptions.ValidationException("床位编号不能为空");
        }
        String assignmentType = command.assignmentType() == null || command.assignmentType().isBlank()
                ? "ADMISSION"
                : BedDomainSupport.oneOf(command.assignmentType(), BedDomainSupport.ASSIGNMENT_TYPES, "分配类型");
        String reason = optionalReason(command.reason());
        BedDomainSupport.optionalVersion(command.version());
        long bedId = BedDomainSupport.requiredId(command.bedId(), "床位编号");
        Long recommendationId = BedDomainSupport.optionalId(command.recommendationId(), "推荐编号");
        return idempotencyGuard.execute(actor.userId(), "C-05:" + id, idempotencyKey, support.canonical(command), () -> {
            BedEntity targetBed = bedMapper.selectById(bedId);
            if (targetBed != null) {
                support.assertNurseWardScope(actor, targetBed.getWardId());
            }
            AssignPlan plan = prepareAssign(actor, id, bedId, assignmentType, reason, recommendationId, command.version());
            return support.write(() -> assignInTransaction(plan));
        });
    }

    public BedAssignment release(String assignmentId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = BedDomainSupport.requiredId(assignmentId, "床位分配编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("原因不能为空");
        }
        String reason = BedDomainSupport.requiredReason(command.reason());
        BedDomainSupport.optionalVersion(command.version());
        String expected = BedDomainSupport.optional(command.expectedStatus());
        return idempotencyGuard.execute(actor.userId(), "C-06:" + id, idempotencyKey, support.canonical(command), () -> {
            BedAssignmentEntity assignment = requireAssignment(id);
            support.assertNurseWardScope(actor, assignment.getWardId());
            if (expected != null && !expected.equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("床位分配状态与预期不一致");
            }
            BedDomainSupport.requireOptionalVersion(assignment.getVersion(), command.version());
            if (!BedDomainSupport.HELD_ASSIGNMENT.contains(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有预留或占用中的床位分配可以释放");
            }
            Long actorId = BedDomainSupport.requireActorId(actor);
            return support.write(() -> releaseInTransaction(id, reason, actorId, command.version()));
        });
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
        InpatientEncounterEntity encounter = support.requireOpenEncounter(encounterId);
        BedDomainSupport.requireOptionalVersion(encounter.getVersion(), version);
        BedEntity bed = requireBed(bedId);
        WardEntity ward = WardAccessGuard.requireWard(wardMapper, bed.getWardId());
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
        String gender = recommendationQueryService.patientGender(encounter);
        if (!recommendationQueryService.genderAllows(gender, room, recommendationQueryService.occupantGenderByRoom(encounterId))) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
        requireIsolation(encounter, ward, room);
        if (holdsBed(encounterId) && !"TRANSFER".equals(assignmentType)) {
            throw new DomainExceptions.StateConflictException("患者当前已有预留或占用床位，如需换床请使用「转床」功能");
        }
        boolean overflow = temporaryBedService.overflowBed(bed);
        if (overflow && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        if (recommendationId != null) {
            support.requireUsableRecommendation(recommendationId, encounterId, BedDomainSupport.TYPE_BED);
        }
        BedDomainSupport.requireActorId(actor);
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
        support.lockWardThenEncounter(support.wardIds(preview, previewBed, heldAssignments(plan.encounterId)), plan.encounterId);
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = support.requireOpenEncounter(plan.encounterId);
        BedDomainSupport.requireOptionalVersion(encounter.getVersion(), plan.version);
        BedEntity bed = requireBed(plan.bedId);
        if (!bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        requirePlacementStillOpen(encounter, bed);
        boolean overflow = temporaryBedService.overflowBed(bed);
        boolean chief = plan.actorUserId != null && chiefActor();
        if (overflow && !chief) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        Long actorId = BedDomainSupport.requireActorId(ActorContext.requireStaff());
        LocalDateTime now = support.utcNow();
        List<BedAssignmentEntity> held = heldAssignments(plan.encounterId);
        if (!held.isEmpty() && !"TRANSFER".equals(plan.assignmentType)) {
            throw new DomainExceptions.StateConflictException("患者当前已有预留或占用床位，如需换床请使用「转床」功能");
        }
        if ("TRANSFER".equals(plan.assignmentType)) {
            for (BedAssignmentEntity previous : held) {
                releaseHeldBed(previous, actorId, now, "转床释放原床位");
            }
            sqlSession.clearCache();
            encounter = support.requireOpenEncounter(plan.encounterId);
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
            support.acceptRecommendation(plan.recommendationId, encounter.getId(), BedDomainSupport.TYPE_BED, assignment.getId(), actorId, now);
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
        Long recommendationId = BedDomainSupport.optionalId(bedRecommendationId, "床位推荐编号");
        String safeReason = optionalReason(reason);
        Long actorId = BedDomainSupport.requireActorId(actor);
        return support.write(() -> {
            sqlSession.clearCache();
            InpatientEncounterEntity preview = encounterMapper.selectById(encounterId);
            if (preview == null) {
                throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
            }
            BedEntity previewBed = bedMapper.selectById(bedId);
            if (previewBed == null) {
                throw new DomainExceptions.ResourceNotFoundException("床位不存在");
            }
            support.assertNurseWardScope(actor, previewBed.getWardId());
            support.lockWardThenEncounter(support.wardIds(preview, previewBed, heldAssignments(encounterId)), encounterId);
            sqlSession.clearCache();
            InpatientEncounterEntity encounter = support.requireOpenEncounter(encounterId);
            BedEntity bed = requireBed(bedId);
            if (!bedFree(bed)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            requirePlacementStillOpen(encounter, bed);
            // 接收预留再按传入申请复核隔离（encounter 尚未回填 applicationId 时也不漏检）。
            InpatientApplicationEntity reserveApplication = applicationMapper == null
                    ? null : applicationMapper.selectById(applicationId);
            if (reserveApplication != null && BedDomainSupport.flag(reserveApplication.getIsolationRequired())
                    && !recommendationQueryService.isolationRoom(WardAccessGuard.requireWard(wardMapper, bed.getWardId()), requireRoom(bed.getRoomId()),
                            reserveApplication.getIsolationType())) {
                throw new DomainExceptions.StateConflictException(
                        "床位不满足患者隔离约束：需隔离病房（隔离类型与申请一致），接收预留不能绕过");
            }
            boolean overflow = temporaryBedService.overflowBed(bed);
            if (overflow && !ActorContext.requireStaff().hasRole(RoleCode.CHIEF)) {
                throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
            }
            if (recommendationId != null) {
                support.requireUsableApplicationRecommendation(recommendationId, applicationId, BedDomainSupport.TYPE_BED);
            }
            LocalDateTime now = support.utcNow();
            List<BedAssignmentEntity> held = heldAssignments(encounterId);
            if (!held.isEmpty()) {
                throw new DomainExceptions.StateConflictException("患者当前已有预留或占用床位，如需换床请使用「转床」功能");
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
                support.acceptApplicationRecommendation(
                        recommendationId, applicationId, BedDomainSupport.TYPE_BED, assignment.getId(), actorId, now);
            }
            sqlSession.clearCache();
            BedAssignmentEntity stored = assignmentMapper.selectById(assignment.getId());
            return toAssignment(stored == null ? assignment : stored);
        });
    }

    /** 取消已接收申请时释放该 PRE_ADMISSION encounter 持有的预留床位；与取消在同一外层事务内。 */
    public void releaseForCancelledEncounter(long encounterId, Long actorId, String reason) {
        support.write(() -> {
            sqlSession.clearCache();
            List<BedAssignmentEntity> heldPreview = heldAssignments(encounterId);
            if (heldPreview.isEmpty()) {
                return Boolean.TRUE;
            }
            InpatientEncounterEntity previewEncounter = encounterMapper.selectById(encounterId);
            BedEntity firstBed = heldPreview.get(0).getBedId() == null
                    ? null : bedMapper.selectById(heldPreview.get(0).getBedId());
            if (previewEncounter != null) {
                support.lockWardThenEncounter(support.wardIds(previewEncounter, firstBed, heldPreview), encounterId);
            } else {
                support.lockWards(support.wardIds(null, firstBed, heldPreview));
            }
            sqlSession.clearCache();
            List<BedAssignmentEntity> held = heldAssignments(encounterId);
            LocalDateTime now = support.utcNow();
            String safeReason = reason == null || reason.isBlank() ? "取消入院申请释放预留床位" : reason;
            for (BedAssignmentEntity assignment : held) {
                releaseHeldBed(assignment, actorId, now, safeReason);
            }
            return Boolean.TRUE;
        });
    }

    private BedAssignment releaseInTransaction(long assignmentId, String reason, Long actorId, Long version) {
        sqlSession.clearCache();
        BedAssignmentEntity preview = requireAssignment(assignmentId);
        InpatientEncounterEntity previewEncounter = preview.getEncounterId() == null
                ? null : encounterMapper.selectById(preview.getEncounterId());
        BedEntity previewBed = preview.getBedId() == null ? null : bedMapper.selectById(preview.getBedId());
        if (previewEncounter != null) {
            support.lockWardThenEncounter(support.wardIds(previewEncounter, previewBed, List.of(preview)), previewEncounter.getId());
        } else {
            support.lockWards(support.wardIds(null, previewBed, List.of(preview)));
        }
        sqlSession.clearCache();
        BedAssignmentEntity assignment = requireAssignment(assignmentId);
        BedDomainSupport.requireOptionalVersion(assignment.getVersion(), version);
        if (!BedDomainSupport.HELD_ASSIGNMENT.contains(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有预留或占用中的床位分配可以释放");
        }
        LocalDateTime now = support.utcNow();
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

    private boolean holdsBed(long encounterId) {
        Long count = assignmentMapper.selectCount(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, BedDomainSupport.HELD_ASSIGNMENT));
        return count != null && count > 0;
    }

    private List<BedAssignmentEntity> heldAssignments(long encounterId) {
        return assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, BedDomainSupport.HELD_ASSIGNMENT)
                .orderByDesc(BedAssignmentEntity::getId));
    }

    private boolean bedFree(BedEntity bed) {
        return bed != null
                && "AVAILABLE".equals(bed.getStatus())
                && !BedDomainSupport.flag(bed.getLocked())
                && bed.getArchivedAt() == null;
    }

    private void occupyBed(BedEntity bed) {
        int rows;
        try {
            rows = bedMapper.updateById(bed);
        } catch (RuntimeException ex) {
            if (BedDomainSupport.isDuplicate(ex)) {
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
            if (BedDomainSupport.isDuplicate(ex)) {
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

    private BedEntity requireBed(long id) {
        sqlSession.clearCache();
        BedEntity bed = bedMapper.selectById(id);
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        return bed;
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

    private BedAssignmentEntity requireAssignment(long id) {
        sqlSession.clearCache();
        BedAssignmentEntity assignment = assignmentMapper.selectById(id);
        if (assignment == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位分配不存在");
        }
        return assignment;
    }

    private BedAssignment toAssignment(BedAssignmentEntity entity) {
        return new BedAssignment(
                BedDomainSupport.text(entity.getId()),
                BedDomainSupport.text(entity.getEncounterId()),
                BedDomainSupport.text(entity.getBedId()),
                BedDomainSupport.text(entity.getWardId()),
                BedDomainSupport.text(entity.getRoomId()),
                entity.getAssignmentType(),
                entity.getStatus(),
                BedDomainSupport.text(entity.getRecommendationId()),
                entity.getApprovalLevel(),
                BedDomainSupport.text(entity.getSecondaryApprovedBy()),
                BedDomainSupport.utc(entity.getSecondaryApprovedAt()),
                entity.getReason(),
                BedDomainSupport.text(entity.getAssignedBy()),
                BedDomainSupport.utc(entity.getReservedAt()),
                BedDomainSupport.utc(entity.getStartedAt()),
                BedDomainSupport.utc(entity.getEndedAt())
        );
    }

    private boolean chiefActor() {
        return ActorContext.requireStaff().hasRole(RoleCode.CHIEF);
    }

    private void requirePlacementStillOpen(InpatientEncounterEntity encounter, BedEntity bed) {
        WardEntity ward = WardAccessGuard.requireWard(wardMapper, bed.getWardId());
        RoomEntity room = requireRoom(bed.getRoomId());
        if (!"ACTIVE".equals(ward.getStatus()) || !"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("床位所属病区或病房未启用");
        }
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        if (!recommendationQueryService.genderAllows(recommendationQueryService.patientGender(encounter), room, recommendationQueryService.occupantGenderByRoom(encounter.getId()))) {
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
        InpatientApplicationEntity application = recommendationQueryService.applicationOf(encounter);
        if (application == null || !BedDomainSupport.flag(application.getIsolationRequired())) {
            return;
        }
        if (!recommendationQueryService.isolationRoom(ward, room, application.getIsolationType())) {
            throw new DomainExceptions.StateConflictException(
                    "床位不满足患者隔离约束：需隔离病房（隔离类型与申请一致），手动分床/转床/预留不能绕过");
        }
    }

    private static String optionalReason(String raw) {
        String text = BedDomainSupport.optional(raw);
        if (text != null && text.length() > 500) {
            throw new DomainExceptions.ValidationException("原因不能超过 500 字");
        }
        return text;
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
}
