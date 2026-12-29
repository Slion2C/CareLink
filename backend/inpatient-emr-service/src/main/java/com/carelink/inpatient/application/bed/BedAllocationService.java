package com.carelink.inpatient.application.bed;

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
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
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

    private final BedDomainSupport support;
    private final BedAssignmentStore store;
    private final TemporaryBedService temporaryBedService;
    private final BedRecommendationQueryService recommendationQueryService;
    private final IdempotencyGuard idempotencyGuard;
    private final BedRepository bedRepository;
    private final WardRepository wardRepository;
    private final InpatientEncounterRepository encounterRepository;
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
        this.store = new BedAssignmentStore(support);
        this.temporaryBedService = temporaryBedService;
        this.recommendationQueryService = recommendationQueryService;
        this.idempotencyGuard = idempotencyGuard;
        this.bedRepository = support.bedRepository;
        this.wardRepository = support.wardRepository;
        this.encounterRepository = support.encounterRepository;
        this.assignmentMapper = support.assignmentMapper;
        this.applicationMapper = support.applicationMapper;
        this.sqlSession = support.sqlSession;
    }

    public BedAllocationService(
            BedRepository bedRepository,
            RoomMapper roomMapper,
            WardRepository wardRepository,
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            InpatientEncounterRepository encounterRepository,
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
                bedRepository, roomMapper, wardRepository, roomTypeMapper, careLevelMapper,
                encounterRepository, assignmentMapper, recommendationMapper, patientPort,
                objectMapper, sqlSession, clock, transactionManager, bedProperties, applicationMapper
        ), idempotencyGuard));
    }

    private static Components assemble(BedDomainSupport support, IdempotencyGuard idempotencyGuard) {
        TemporaryBedService temporaryBedService = new TemporaryBedService(support, idempotencyGuard);
        return new Components(
                support,
                temporaryBedService,
                // 旧构造路径无 StaffPort：空床责任回落不生效，病区/科室口径不变（Spring 路径注入真实 StaffPort）。
                new BedRecommendationQueryService(support, temporaryBedService, idempotencyGuard, null),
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
        String reason = BedAssignmentStore.optionalReason(command.reason());
        BedDomainSupport.optionalVersion(command.version());
        long bedId = BedDomainSupport.requiredId(command.bedId(), "床位编号");
        Long recommendationId = BedDomainSupport.optionalId(command.recommendationId(), "推荐编号");
        return idempotencyGuard.execute(actor.userId(), "C-05:" + id, idempotencyKey, support.canonical(command), () -> {
            BedEntity targetBed = bedRepository.selectById(bedId);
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
            BedAssignmentEntity assignment = store.requireAssignment(id);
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
        BedEntity bed = store.requireBed(bedId);
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, bed.getWardId());
        RoomEntity room = store.requireRoom(bed.getRoomId());
        if (!"ACTIVE".equals(ward.getStatus()) || !"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("床位所属病区或病房未启用");
        }
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        if (!store.bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        String gender = recommendationQueryService.patientGender(encounter);
        java.util.Map<Long, String> occupantGender = recommendationQueryService.occupantGenderByRoom(encounterId);
        if (!recommendationQueryService.genderAllows(gender, room, occupantGender)) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
        requireIsolation(encounter, ward, room);
        if (store.holdsBed(encounterId) && !"TRANSFER".equals(assignmentType)) {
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
        return new AssignPlan(actor.userId(), encounterId, bedId, assignmentType, reason, recommendationId, overflow, version,
                new GenderFacts(gender, occupantGender));
    }

    private BedAssignment assignInTransaction(AssignPlan plan) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterRepository.selectById(plan.encounterId);
        if (preview == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        BedEntity previewBed = bedRepository.selectById(plan.bedId);
        if (previewBed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        support.lockWardThenEncounter(support.wardIds(preview, previewBed, store.heldAssignments(plan.encounterId)), plan.encounterId);
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = support.requireOpenEncounter(plan.encounterId);
        BedDomainSupport.requireOptionalVersion(encounter.getVersion(), plan.version);
        BedEntity bed = store.requireBed(plan.bedId);
        if (!store.bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        requirePlacementStillOpen(encounter, bed, plan.genderFacts);
        boolean overflow = temporaryBedService.overflowBed(bed);
        boolean chief = plan.actorUserId != null && chiefActor();
        if (overflow && !chief) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        Long actorId = BedDomainSupport.requireActorId(ActorContext.requireStaff());
        LocalDateTime now = support.utcNow();
        List<BedAssignmentEntity> held = store.heldAssignments(plan.encounterId);
        if (!held.isEmpty() && !"TRANSFER".equals(plan.assignmentType)) {
            throw new DomainExceptions.StateConflictException("患者当前已有预留或占用床位，如需换床请使用「转床」功能");
        }
        if ("TRANSFER".equals(plan.assignmentType)) {
            for (BedAssignmentEntity previous : held) {
                store.releaseHeldBed(previous, actorId, now, "转床释放原床位");
            }
            sqlSession.clearCache();
            encounter = support.requireOpenEncounter(plan.encounterId);
            bed = store.requireBed(plan.bedId);
            if (!store.bedFree(bed)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            requirePlacementStillOpen(encounter, bed, plan.genderFacts);
        }
        String nextStatus = "IN_HOSPITAL".equals(encounter.getStatus()) ? "OCCUPIED" : "RESERVED";
        bed.setStatus(nextStatus);
        bed.setCurrentEncounterId(encounter.getId());
        bed.setUpdatedBy(actorId);
        store.occupyBed(bed);
        BedAssignmentEntity assignment = store.newAssignment(encounter, bed, plan.assignmentType, plan.reason,
                plan.recommendationId, actorId,
                "IN_HOSPITAL".equals(encounter.getStatus()) ? "ACTIVE" : "RESERVED", now, overflow);
        store.insertAssignment(assignment);
        store.replaceEncounterBed(encounter, bed.getWardId(), bed.getRoomId(), bed.getId(), actorId, now);
        store.markApplicationBedReady(encounter, actorId, now);
        if (plan.recommendationId != null) {
            support.acceptRecommendation(plan.recommendationId, encounter.getId(), BedDomainSupport.TYPE_BED, assignment.getId(), actorId, now);
        }
        sqlSession.clearCache();
        BedAssignmentEntity stored = assignmentMapper.selectById(assignment.getId());
        return store.toAssignment(stored == null ? assignment : stored);
    }

    /**
     * 入院接收事务内预留床位：锁定病区→encounter 后复核空床/性别/病区科室/超限加床权限，
     * 更新 bed=RESERVED/current_encounter_id、写 bed_assignment(RESERVED, ADMISSION, recommendation_id)、
     * 回填 encounter ward/room/bed，并把申请级推荐（encounter_id=null && application_id=id）标记 ACCEPTED。
     */
    /** 事务外预查的性别事实：患者性别 + 同房占用性别，事务内只用它复核本地床位状态。 */
    public record GenderFacts(String gender, java.util.Map<Long, String> occupantGenderByRoom) {
    }

    /** 入院接收前事务外预查性别事实（申请级患者访问上下文，encounter 尚未创建时也可用）。 */
    public GenderFacts precheckGenderForApplication(InpatientApplicationEntity application) {
        return new GenderFacts(
                recommendationQueryService.applicationGender(application),
                recommendationQueryService.occupantGenderByRoom(null));
    }

    /**
     * 独立调用入口：先事务外预查性别事实再进写事务。已被外层事务包裹的调用方
     * （入院接收）须改用带 GenderFacts 的重载并在外层事务前预查，避免事务内远程调用。
     */
    public BedAssignment reserveForApplication(
            long encounterId,
            long bedId,
            String bedRecommendationId,
            long applicationId,
            String reason
    ) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(encounterId);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        GenderFacts facts = new GenderFacts(
                recommendationQueryService.patientGender(encounter),
                recommendationQueryService.occupantGenderByRoom(encounterId));
        return reserveForApplication(encounterId, bedId, bedRecommendationId, applicationId, reason, facts);
    }

    public BedAssignment reserveForApplication(
            long encounterId,
            long bedId,
            String bedRecommendationId,
            long applicationId,
            String reason,
            GenderFacts genderFacts
    ) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        Long recommendationId = BedDomainSupport.optionalId(bedRecommendationId, "床位推荐编号");
        String safeReason = BedAssignmentStore.optionalReason(reason);
        Long actorId = BedDomainSupport.requireActorId(actor);
        return support.write(() -> {
            sqlSession.clearCache();
            InpatientEncounterEntity preview = encounterRepository.selectById(encounterId);
            if (preview == null) {
                throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
            }
            BedEntity previewBed = bedRepository.selectById(bedId);
            if (previewBed == null) {
                throw new DomainExceptions.ResourceNotFoundException("床位不存在");
            }
            support.assertNurseWardScope(actor, previewBed.getWardId());
            support.lockWardThenEncounter(support.wardIds(preview, previewBed, store.heldAssignments(encounterId)), encounterId);
            sqlSession.clearCache();
            InpatientEncounterEntity encounter = support.requireOpenEncounter(encounterId);
            BedEntity bed = store.requireBed(bedId);
            if (!store.bedFree(bed)) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
            }
            requirePlacementStillOpen(encounter, bed, genderFacts);
            // 接收预留再按传入申请复核隔离（encounter 尚未回填 applicationId 时也不漏检）。
            InpatientApplicationEntity reserveApplication = applicationMapper == null
                    ? null : applicationMapper.selectById(applicationId);
            if (reserveApplication != null && BedDomainSupport.flag(reserveApplication.getIsolationRequired())
                    && !recommendationQueryService.isolationRoom(WardAccessGuard.requireWard(wardRepository, bed.getWardId()), store.requireRoom(bed.getRoomId()),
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
            List<BedAssignmentEntity> held = store.heldAssignments(encounterId);
            if (!held.isEmpty()) {
                throw new DomainExceptions.StateConflictException("患者当前已有预留或占用床位，如需换床请使用「转床」功能");
            }
            bed.setStatus("RESERVED");
            bed.setCurrentEncounterId(encounter.getId());
            bed.setUpdatedBy(actorId);
            store.occupyBed(bed);
            BedAssignmentEntity assignment = store.newAssignment(encounter, bed, "ADMISSION", safeReason,
                    recommendationId, actorId, "RESERVED", now, overflow);
            store.insertAssignment(assignment);
            store.replaceEncounterBed(encounter, bed.getWardId(), bed.getRoomId(), bed.getId(), actorId, now);
            if (recommendationId != null) {
                support.acceptApplicationRecommendation(
                        recommendationId, applicationId, BedDomainSupport.TYPE_BED, assignment.getId(), actorId, now);
            }
            sqlSession.clearCache();
            BedAssignmentEntity stored = assignmentMapper.selectById(assignment.getId());
            return store.toAssignment(stored == null ? assignment : stored);
        });
    }

    /** 取消已接收申请时释放该 PRE_ADMISSION encounter 持有的预留床位；与取消在同一外层事务内。 */
    public void releaseForCancelledEncounter(long encounterId, Long actorId, String reason) {
        support.write(() -> {
            sqlSession.clearCache();
            List<BedAssignmentEntity> heldPreview = store.heldAssignments(encounterId);
            if (heldPreview.isEmpty()) {
                return Boolean.TRUE;
            }
            InpatientEncounterEntity previewEncounter = encounterRepository.selectById(encounterId);
            BedEntity firstBed = heldPreview.get(0).getBedId() == null
                    ? null : bedRepository.selectById(heldPreview.get(0).getBedId());
            if (previewEncounter != null) {
                support.lockWardThenEncounter(support.wardIds(previewEncounter, firstBed, heldPreview), encounterId);
            } else {
                support.lockWards(support.wardIds(null, firstBed, heldPreview));
            }
            sqlSession.clearCache();
            List<BedAssignmentEntity> held = store.heldAssignments(encounterId);
            LocalDateTime now = support.utcNow();
            String safeReason = reason == null || reason.isBlank() ? "取消入院申请释放预留床位" : reason;
            for (BedAssignmentEntity assignment : held) {
                store.releaseHeldBed(assignment, actorId, now, safeReason);
            }
            return Boolean.TRUE;
        });
    }

    private BedAssignment releaseInTransaction(long assignmentId, String reason, Long actorId, Long version) {
        sqlSession.clearCache();
        BedAssignmentEntity preview = store.requireAssignment(assignmentId);
        InpatientEncounterEntity previewEncounter = preview.getEncounterId() == null
                ? null : encounterRepository.selectById(preview.getEncounterId());
        BedEntity previewBed = preview.getBedId() == null ? null : bedRepository.selectById(preview.getBedId());
        if (previewEncounter != null) {
            support.lockWardThenEncounter(support.wardIds(previewEncounter, previewBed, List.of(preview)), previewEncounter.getId());
        } else {
            support.lockWards(support.wardIds(null, previewBed, List.of(preview)));
        }
        sqlSession.clearCache();
        BedAssignmentEntity assignment = store.requireAssignment(assignmentId);
        BedDomainSupport.requireOptionalVersion(assignment.getVersion(), version);
        if (!BedDomainSupport.HELD_ASSIGNMENT.contains(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有预留或占用中的床位分配可以释放");
        }
        LocalDateTime now = support.utcNow();
        store.releaseHeldBed(assignment, actorId, now, reason);
        sqlSession.clearCache();
        BedAssignmentEntity stored = assignmentMapper.selectById(assignmentId);
        return store.toAssignment(stored == null ? assignment : stored);
    }

    private boolean chiefActor() {
        return ActorContext.requireStaff().hasRole(RoleCode.CHIEF);
    }

    /**
     * 事务内本地复核：病区/病房启用、科室归属、隔离以本地最新行判定；性别约束用
     * 事务外预查的患者性别与占用性别事实判定（占用者在预检后变化由床位空闲/行锁
     * 与下一次分床复核兜底），不在事务内调远程 Port。
     */
    private void requirePlacementStillOpen(InpatientEncounterEntity encounter, BedEntity bed, GenderFacts facts) {
        WardEntity ward = WardAccessGuard.requireWard(wardRepository, bed.getWardId());
        RoomEntity room = store.requireRoom(bed.getRoomId());
        if (!"ACTIVE".equals(ward.getStatus()) || !"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("床位所属病区或病房未启用");
        }
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        if (!recommendationQueryService.genderAllows(facts.gender(), room, facts.occupantGenderByRoom())) {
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

    private record AssignPlan(
            String actorUserId,
            long encounterId,
            long bedId,
            String assignmentType,
            String reason,
            Long recommendationId,
            boolean overflow,
            Long version,
            GenderFacts genderFacts
    ) {
    }
}
