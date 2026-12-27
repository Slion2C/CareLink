package com.carelink.inpatient.application.encounter;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.admission.ActiveEncounterGuard;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.application.encounter.EncounterModels.AdmitEncounterRequest;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterModels.TransferEncounterRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.EncounterBlockingReferenceRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
@Service
public class EncounterCommandService {
    private final EncounterPlacementGuard guard;
    private final EncounterReissueService reissueService;
    private final TransactionTemplate transactionTemplate;
    private final InpatientEncounterRepository encounterRepository;
    private final InpatientApplicationMapper applicationMapper;
    private final BedRepository bedRepository;
    private final BedAssignmentMapper assignmentMapper;
    private final DoctorAssignmentMapper doctorMapper;
    private final WardRepository wardRepository;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final AiRecommendationMapper recommendationMapper;
    public EncounterCommandService( InpatientEncounterRepository encounterRepository, InpatientApplicationMapper applicationMapper, BedRepository bedRepository, BedAssignmentMapper assignmentMapper, DoctorAssignmentMapper doctorMapper, WardRepository wardRepository, RoomMapper roomMapper, CareLevelMapper careLevelMapper, StaffPort staffPort, PatientPort patientPort, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper, SqlSession sqlSession, Clock clock, PlatformTransactionManager transactionManager, JdbcTemplate jdbcTemplate, BedProperties bedProperties, AiRecommendationMapper recommendationMapper
    ) {
        this(assemble(encounterRepository, applicationMapper, bedRepository, assignmentMapper, doctorMapper, wardRepository, roomMapper, careLevelMapper, staffPort, patientPort, idempotencyGuard, objectMapper, sqlSession, clock, transactionManager, jdbcTemplate, bedProperties, recommendationMapper));
    }
    private static Components assemble( InpatientEncounterRepository encounterRepository, InpatientApplicationMapper applicationMapper, BedRepository bedRepository, BedAssignmentMapper assignmentMapper, DoctorAssignmentMapper doctorMapper, WardRepository wardRepository, RoomMapper roomMapper, CareLevelMapper careLevelMapper, StaffPort staffPort, PatientPort patientPort, IdempotencyGuard idempotencyGuard, ObjectMapper objectMapper, SqlSession sqlSession, Clock clock, PlatformTransactionManager transactionManager, JdbcTemplate jdbcTemplate, BedProperties bedProperties, AiRecommendationMapper recommendationMapper
    ) {
        EncounterPlacementGuard guard = new EncounterPlacementGuard( encounterRepository, applicationMapper, bedRepository, assignmentMapper, doctorMapper, wardRepository, roomMapper, careLevelMapper, staffPort, patientPort, idempotencyGuard, objectMapper, sqlSession, clock, bedProperties, recommendationMapper);
        EncounterReissueService reissue = new EncounterReissueService( guard, new EncounterBlockingReferenceRepository(jdbcTemplate), transactionManager);
        return new Components(guard, reissue, transactionManager);
    }
    private EncounterCommandService(Components components) {
        this(components.guard, components.reissueService, components.transactionManager);
    }
    private record Components(EncounterPlacementGuard guard, EncounterReissueService reissueService, PlatformTransactionManager transactionManager) {
    }
    @Autowired
    public EncounterCommandService( EncounterPlacementGuard guard, EncounterReissueService reissueService, PlatformTransactionManager transactionManager
    ) {
        this.guard = guard;
        this.reissueService = reissueService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.encounterRepository = guard.encounterRepository;
        this.applicationMapper = guard.applicationMapper;
        this.bedRepository = guard.bedRepository;
        this.assignmentMapper = guard.assignmentMapper;
        this.doctorMapper = guard.doctorMapper;
        this.wardRepository = guard.wardRepository;
        this.staffPort = guard.staffPort;
        this.patientPort = guard.patientPort;
        this.idempotencyGuard = guard.idempotencyGuard;
        this.objectMapper = guard.objectMapper;
        this.sqlSession = guard.sqlSession;
        this.clock = guard.clock;
        this.recommendationMapper = guard.recommendationMapper;
    }
    public Encounter reissue(String encounterId, String idempotencyKey, ReasonRequest command) {
        return reissueService.reissue(encounterId, idempotencyKey, command);
    }
    public Encounter admit(String encounterId, String idempotencyKey, AdmitEncounterRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole( RoleCode.HEAD_NURSE, RoleCode.NURSE, RoleCode.ATTENDING, RoleCode.CHIEF);
        long id = EncounterQueryService.requiredId(encounterId, "住院记录编号");
        AdmitEncounterRequest safe = command == null
                ? new AdmitEncounterRequest(null, null, null, null, null, null)
                : command;
        AdmissionRules.optionalVersion(safe.version());
        Long attending = EncounterQueryService.optionalId(safe.attendingDoctorId(), "责任医生编号");
        Long resident = EncounterQueryService.optionalId(safe.residentDoctorId(), "住院医生编号");
        Long careLevelId = EncounterQueryService.optionalId(safe.careLevelId(), "护理级别编号");
        Long bedId = EncounterQueryService.optionalId(safe.bedId(), "床位编号");
        LocalDateTime requestedTime = parseAdmissionTime(safe.admissionTime());
        Long actorId = EncounterPlacementGuard.actorId(actor);
        return guard.idempotencyGuard.execute(actor.userId(), "B-03:" + id, idempotencyKey, canonical(safe), () -> {
            InpatientEncounterEntity encounter = guard.requireEncounter(id);
            if (!"PRE_ADMISSION".equals(encounter.getStatus())) { throw new DomainExceptions.StateConflictException("只有预住院记录可以办理正式入院"); }
            // 重复住院拦截：除本条预住院外患者不得另有未出院住院记录
            ActiveEncounterGuard.requireNoActiveEncounter( guard.encounterRepository, guard.wardRepository, guard.bedRepository, encounter.getPatientId(), encounter.getId());
            EncounterPlacementGuard.requireOptionalVersion(encounter.getVersion(), safe.version());
            if (attending != null) { guard.requireDoctor(attending, encounter.getAdmittingDepartmentId()); }
            if (resident != null) { guard.requireDoctor(resident, encounter.getAdmittingDepartmentId()); }
            if (careLevelId != null) { guard.requireActiveCareLevel(careLevelId); }
            BedAssignmentEntity reserved = guard.reservedMatch(id, bedId);
            // 性别事实事务外预查（仅有床/预留路径），事务内只用预查结果复核本地床位。
            String gender = bedId != null || reserved != null ? guard.patientGender(encounter) : null;
            if (bedId != null && (reserved == null || !Objects.equals(reserved.getBedId(), bedId))) { guard.requireBedForAdmit(encounter, bedId, actor, gender); } else if (reserved != null) { guard.requireReservedPlacement(encounter, guard.requireBed(reserved.getBedId()), actor, gender); }
            AdmitPlan plan = new AdmitPlan( id, actor.userId(), actorId, requestedTime, attending, resident, careLevelId, bedId, safe.version(), gender);
            write(() -> admitInTransaction(plan));
            return guard.reload(id);
        });
    }
    public Encounter transfer(String encounterId, String idempotencyKey, TransferEncounterRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = EncounterQueryService.requiredId(encounterId, "住院记录编号");
        if (command == null) { throw new DomainExceptions.ValidationException("转科转床内容不能为空"); }
        String reason = AdmissionRules.reason(command.reason());
        AdmissionRules.requireVersion(command.version());
        Long departmentId = EncounterQueryService.optionalId(command.targetDepartmentId(), "目标科室编号");
        Long wardId = EncounterQueryService.optionalId(command.targetWardId(), "目标病区编号");
        Long roomId = EncounterQueryService.optionalId(command.targetRoomId(), "目标病房编号");
        Long bedId = EncounterQueryService.optionalId(command.targetBedId(), "目标床位编号");
        Long targetAttendingDoctorId = EncounterQueryService.optionalId( command.targetAttendingDoctorId(), "目标责任医生编号");
        Long recommendationId = EncounterQueryService.optionalId(command.recommendationId(), "推荐编号");
        if (departmentId == null && wardId == null && bedId == null) { throw new DomainExceptions.ValidationException("至少指定目标科室、目标病区或目标床位"); }
        Long actorId = EncounterPlacementGuard.actorId(actor);
        return guard.idempotencyGuard.execute(actor.userId(), "B-04:" + id, idempotencyKey, canonical(command), () -> {
            InpatientEncounterEntity encounter = guard.requireEncounter(id);
            if (!"IN_HOSPITAL".equals(encounter.getStatus())) { throw new DomainExceptions.StateConflictException("只有在院记录可以转科或转床"); }
            EncounterPlacementGuard.requireOptionalVersion(encounter.getVersion(), command.version());
            if (departmentId != null) { guard.requireActiveDepartment(departmentId); }
            if (bedId != null) { guard.requireTransferBed(encounter, departmentId, wardId, roomId, bedId, actor, guard.patientGender(encounter)); } else {
                if (wardId != null) { guard.requireWardForTransfer(wardId, departmentId, encounter.getAdmittingDepartmentId()); }
                if (roomId != null) { guard.requireRoomForTransfer(roomId, wardId, encounter.getWardId()); }
            }
            Long targetDepartmentId = guard.targetDepartment(encounter, departmentId, wardId, bedId);
            if (targetAttendingDoctorId != null) { guard.requireTransferDoctor(targetAttendingDoctorId, targetDepartmentId); }
            if (recommendationId != null) { guard.requireUsableTransferRecommendation(recommendationId, id); }
            String gender = bedId != null ? guard.patientGender(encounter) : null;
            TransferPlan plan = new TransferPlan( id, actor.userId(), actorId, departmentId, wardId, roomId, bedId, reason, command.version(), targetAttendingDoctorId, recommendationId, gender, targetDepartmentId);
            write(() -> transferInTransaction(plan));
            return guard.reload(id);
        });
    }
    private Boolean admitInTransaction(AdmitPlan plan) {
        guard.sqlSession.clearCache();
        InpatientEncounterEntity encounter = guard.requireEncounter(plan.encounterId);
        if (!"PRE_ADMISSION".equals(encounter.getStatus())) { throw new DomainExceptions.StateConflictException("只有预住院记录可以办理正式入院"); }
        ActiveEncounterGuard.requireNoActiveEncounter( guard.encounterRepository, guard.wardRepository, guard.bedRepository, encounter.getPatientId(), encounter.getId());
        EncounterPlacementGuard.requireOptionalVersion(encounter.getVersion(), plan.version);
        LocalDateTime admissionTime = plan.admissionTime == null ? AdmissionRules.utcNow(guard.clock) : plan.admissionTime;
        Long wardId = encounter.getWardId();
        Long roomId = encounter.getRoomId();
        Long bedId = encounter.getBedId();
        BedAssignmentEntity reserved = guard.reservedMatch(plan.encounterId, plan.bedId);
        boolean activateReserved = reserved != null && (plan.bedId == null || Objects.equals(reserved.getBedId(), plan.bedId));
        if (activateReserved) {
            if (plan.gender == null) { throw new DomainExceptions.StateConflictException("床位预留已变化，请刷新后重试"); }
            BedEntity bed = guard.requireBed(reserved.getBedId());
            guard.requireReservedPlacement(encounter, bed, currentActor(plan.actorUserId), plan.gender);
            occupyFrom(bed, "RESERVED", encounter.getId(), plan.actorId, admissionTime);
            activateAssignment(reserved, plan.actorId, admissionTime);
            wardId = bed.getWardId();
            roomId = bed.getRoomId();
            bedId = bed.getId();
        } else if (plan.bedId != null) {
            for (BedAssignmentEntity previous : guard.reservedAssignments(plan.encounterId)) {
                releaseReserved(previous, plan.actorId, admissionTime);
            }
            guard.sqlSession.clearCache();
            encounter = guard.requireEncounter(plan.encounterId);
            BedEntity target = guard.requireBedForAdmit(encounter, plan.bedId, currentActor(plan.actorUserId), plan.gender);
            boolean overflow = guard.overflowBed(target);
            if (overflow && !currentActor(plan.actorUserId).hasRole(RoleCode.CHIEF)) { throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配"); }
            occupyFrom(target, "AVAILABLE", encounter.getId(), plan.actorId, admissionTime);
            insertAssignment(encounter.getId(), target, "ADMISSION", "ACTIVE", null, plan.actorId, admissionTime, overflow);
            wardId = target.getWardId();
            roomId = target.getRoomId();
            bedId = target.getId();
        }
        if (plan.attendingDoctorId != null) { ensureDoctor(plan.encounterId, plan.attendingDoctorId, "ATTENDING", plan.actorId, admissionTime); }
        if (plan.residentDoctorId != null) { ensureDoctor(plan.encounterId, plan.residentDoctorId, "RESIDENT", plan.actorId, admissionTime); }
        updateAdmitted(encounter, plan, admissionTime, wardId, roomId, bedId);
        markApplicationAdmitted(encounter.getApplicationId(), plan.actorId);
        return Boolean.TRUE;
    }
    private Boolean transferInTransaction(TransferPlan plan) {
        guard.sqlSession.clearCache();
        InpatientEncounterEntity encounter = guard.requireEncounter(plan.encounterId);
        if (!"IN_HOSPITAL".equals(encounter.getStatus())) { throw new DomainExceptions.StateConflictException("只有在院记录可以转科或转床"); }
        EncounterPlacementGuard.requireOptionalVersion(encounter.getVersion(), plan.version);
        AuthenticatedActor actor = currentActor(plan.actorUserId);
        // 科室启用/目标医生已在事务外远程校验；事务内只复核目标科室与预检一致（本地事实）。
        if (!Objects.equals(guard.targetDepartment(encounter, plan.departmentId, plan.wardId, plan.bedId), plan.targetDepartmentId)) {
            throw new DomainExceptions.StateConflictException("转科目标科室已变化，请刷新后重试");
        }
        BedEntity target = null;
        if (plan.bedId != null) { target = guard.requireTransferBed(encounter, plan.departmentId, plan.wardId, plan.roomId, plan.bedId, actor, plan.gender); } else {
            if (plan.wardId != null) { guard.requireWardForTransfer(plan.wardId, plan.departmentId, encounter.getAdmittingDepartmentId()); }
            if (plan.roomId != null) { guard.requireRoomForTransfer(plan.roomId, plan.wardId, encounter.getWardId()); }
        }
        if (plan.recommendationId != null) { guard.requireUsableTransferRecommendation(plan.recommendationId, plan.encounterId); }
        LocalDateTime now = AdmissionRules.utcNow(guard.clock);
        List<BedAssignmentEntity> active = guard.assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, plan.encounterId)
                .eq(BedAssignmentEntity::getStatus, "ACTIVE"));
        boolean released = !active.isEmpty();
        for (BedAssignmentEntity row : active) {
            releaseOccupied(row, plan.actorId, now, plan.reason);
        }
        guard.sqlSession.clearCache();
        encounter = guard.requireEncounter(plan.encounterId);
        Long departmentId = plan.departmentId;
        if (departmentId == null && target != null) {
            WardEntity targetWard = guard.wardRepository.selectById(target.getWardId());
            departmentId = targetWard == null ? null : targetWard.getDepartmentId();
        }
        if (departmentId == null) { departmentId = encounter.getAdmittingDepartmentId(); }
        Long wardId = encounter.getWardId();
        Long roomId = encounter.getRoomId();
        Long bedId = encounter.getBedId();
        Long bedAssignmentId = null;
        if (target != null) {
            target = guard.requireTransferBed(encounter, plan.departmentId, plan.wardId, plan.roomId, plan.bedId, actor, plan.gender);
            boolean overflow = guard.overflowBed(target);
            if (overflow && !actor.hasRole(RoleCode.CHIEF)) { throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配"); }
            occupyFrom(target, "AVAILABLE", encounter.getId(), plan.actorId, now);
            bedAssignmentId = insertAssignment(encounter.getId(), target, "TRANSFER", "ACTIVE", plan.reason, plan.actorId, now, overflow, plan.recommendationId);
            wardId = target.getWardId();
            roomId = target.getRoomId();
            bedId = target.getId();
        } else if (released) {
            wardId = plan.wardId == null ? wardId : plan.wardId;
            roomId = plan.roomId;
            bedId = null;
        } else {
            if (plan.wardId != null) { wardId = plan.wardId; }
            if (plan.roomId != null) { roomId = plan.roomId; }
        }
        updateTransferred(encounter, plan.actorId, now, departmentId, wardId, roomId, bedId, released && target == null, plan.targetAttendingDoctorId);
        Long doctorAssignmentId = null;
        if (plan.targetAttendingDoctorId != null) { doctorAssignmentId = handoverAttendingDoctor(plan, now); }
        if (plan.recommendationId != null) { acceptTransferRecommendation(plan.recommendationId, plan.encounterId, doctorAssignmentId != null ? doctorAssignmentId : bedAssignmentId, plan.actorId, now); }
        return Boolean.TRUE;
    }
    private void updateAdmitted(InpatientEncounterEntity encounter, AdmitPlan plan, LocalDateTime admissionTime, Long wardId, Long roomId, Long bedId) {
        LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getStatus, "IN_HOSPITAL")
                .set(InpatientEncounterEntity::getAdmissionTime, admissionTime)
                .set(InpatientEncounterEntity::getUpdatedBy, plan.actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, admissionTime)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
        if (plan.attendingDoctorId != null) { update.set(InpatientEncounterEntity::getAttendingDoctorId, plan.attendingDoctorId); }
        if (plan.residentDoctorId != null) { update.set(InpatientEncounterEntity::getResidentDoctorId, plan.residentDoctorId); }
        if (plan.careLevelId != null) { update.set(InpatientEncounterEntity::getCareLevelId, plan.careLevelId); }
        if (bedId != null) {
            update.set(InpatientEncounterEntity::getWardId, wardId)
                    .set(InpatientEncounterEntity::getRoomId, roomId)
                    .set(InpatientEncounterEntity::getBedId, bedId);
        }
        if (guard.encounterRepository.update(null, update) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试"); }
    }
    private void updateTransferred(InpatientEncounterEntity encounter, Long actorId, LocalDateTime now, Long departmentId, Long wardId, Long roomId, Long bedId, boolean clearBed, Long attendingDoctorId) {
        LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getAdmittingDepartmentId, departmentId)
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
        if (clearBed) {
            if (wardId == null) { update.setSql("ward_id = NULL"); } else {
                update.set(InpatientEncounterEntity::getWardId, wardId);
            }
            update.setSql("room_id = NULL").setSql("bed_id = NULL");
        } else {
            if (wardId == null) { update.setSql("ward_id = NULL"); } else {
                update.set(InpatientEncounterEntity::getWardId, wardId);
            }
            if (roomId == null) { update.setSql("room_id = NULL"); } else {
                update.set(InpatientEncounterEntity::getRoomId, roomId);
            }
            if (bedId == null) { update.setSql("bed_id = NULL"); } else {
                update.set(InpatientEncounterEntity::getBedId, bedId);
            }
        }
        if (attendingDoctorId != null) { update.set(InpatientEncounterEntity::getAttendingDoctorId, attendingDoctorId); }
        if (guard.encounterRepository.update(null, update) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试"); }
    }
    private void markApplicationAdmitted(Long applicationId, Long actorId) {
        if (applicationId == null) { return; }
        guard.sqlSession.clearCache();
        InpatientApplicationEntity application = guard.applicationMapper.selectById(applicationId);
        if (application == null) { throw new DomainExceptions.ResourceNotFoundException("住院申请不存在"); }
        if (!"ACCEPTED".equals(application.getStatus()) && !"WAIT_BED".equals(application.getStatus())) { return; }
        LocalDateTime now = AdmissionRules.utcNow(guard.clock);
        int rows = guard.applicationMapper.update(null, new LambdaUpdateWrapper<InpatientApplicationEntity>()
                .eq(InpatientApplicationEntity::getId, application.getId())
                .eq(InpatientApplicationEntity::getVersion, application.getVersion())
                .set(InpatientApplicationEntity::getStatus, "ADMITTED")
                .set(InpatientApplicationEntity::getUpdatedBy, actorId)
                .set(InpatientApplicationEntity::getUpdatedAt, now)
                .set(InpatientApplicationEntity::getVersion, application.getVersion() + 1));
        if (rows != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院申请已被并发修改，请刷新后重试"); }
    }
    private void occupyFrom(BedEntity bed, String expectedStatus, long encounterId, Long actorId, LocalDateTime now) {
        int rows = guard.bedRepository.update(null, new LambdaUpdateWrapper<BedEntity>()
                .eq(BedEntity::getId, bed.getId())
                .eq(BedEntity::getVersion, bed.getVersion())
                .eq(BedEntity::getStatus, expectedStatus)
                .set(BedEntity::getStatus, "OCCUPIED")
                .set(BedEntity::getCurrentEncounterId, encounterId)
                .set(BedEntity::getUpdatedBy, actorId)
                .set(BedEntity::getUpdatedAt, now)
                .set(BedEntity::getVersion, bed.getVersion() + 1)
                .setSql("cleaning_until = NULL"));
        if (rows != 1) { throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用"); }
    }
    private void activateAssignment(BedAssignmentEntity assignment, Long actorId, LocalDateTime admissionTime) {
        assignment.setStatus("ACTIVE");
        assignment.setStartedAt(admissionTime);
        assignment.setUpdatedBy(actorId);
        if (guard.assignmentMapper.updateById(assignment) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试"); }
    }
    private void releaseReserved(BedAssignmentEntity assignment, Long actorId, LocalDateTime now) {
        BedEntity bed = assignment.getBedId() == null ? null : guard.bedRepository.selectById(assignment.getBedId());
        assignment.setStatus("RELEASED");
        assignment.setEndedAt(now);
        assignment.setEndedBy(actorId);
        assignment.setReason("入院换床释放原预留");
        assignment.setUpdatedBy(actorId);
        if (guard.assignmentMapper.updateById(assignment) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试"); }
        if (bed != null) { clearBed(bed, "AVAILABLE", null, actorId, now); }
    }
    private void releaseOccupied(BedAssignmentEntity assignment, Long actorId, LocalDateTime now, String reason) {
        BedEntity bed = assignment.getBedId() == null ? null : guard.bedRepository.selectById(assignment.getBedId());
        assignment.setStatus("RELEASED");
        assignment.setEndedAt(now);
        assignment.setEndedBy(actorId);
        assignment.setReason(reason);
        assignment.setUpdatedBy(actorId);
        if (guard.assignmentMapper.updateById(assignment) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试"); }
        if (bed != null) { clearBed(bed, "CLEANING", now.plusMinutes(30), actorId, now); }
    }
    private void clearBed(BedEntity bed, String status, LocalDateTime cleaningUntil, Long actorId, LocalDateTime now) {
        LambdaUpdateWrapper<BedEntity> update = new LambdaUpdateWrapper<BedEntity>()
                .eq(BedEntity::getId, bed.getId())
                .eq(BedEntity::getVersion, bed.getVersion())
                .set(BedEntity::getStatus, status)
                .set(BedEntity::getUpdatedBy, actorId)
                .set(BedEntity::getUpdatedAt, now)
                .set(BedEntity::getVersion, bed.getVersion() + 1)
                .setSql("current_encounter_id = NULL");
        if (cleaningUntil == null) { update.setSql("cleaning_until = NULL"); } else {
            update.set(BedEntity::getCleaningUntil, cleaningUntil);
        }
        if (guard.bedRepository.update(null, update) != 1) { throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被并发修改，请刷新后重试"); }
    }
    private Long insertAssignment(long encounterId, BedEntity bed, String assignmentType, String status, String reason, Long actorId, LocalDateTime startedAt, boolean overflow) {
        return insertAssignment(encounterId, bed, assignmentType, status, reason, actorId, startedAt, overflow, null);
    }
    private Long insertAssignment(long encounterId, BedEntity bed, String assignmentType, String status, String reason, Long actorId, LocalDateTime startedAt, boolean overflow, Long recommendationId) {
        BedAssignmentEntity assignment = new BedAssignmentEntity();
        assignment.setVersion(0);
        assignment.setEncounterId(encounterId);
        assignment.setBedId(bed.getId());
        assignment.setWardId(bed.getWardId());
        assignment.setRoomId(bed.getRoomId());
        assignment.setAssignmentType(assignmentType);
        assignment.setStatus(status);
        assignment.setReason(reason);
        assignment.setRecommendationId(recommendationId);
        assignment.setAssignedBy(actorId);
        assignment.setStartedAt(startedAt);
        assignment.setCreatedBy(actorId);
        assignment.setUpdatedBy(actorId);
        if (overflow) {
            assignment.setApprovalLevel("SECONDARY_REVIEW");
            assignment.setSecondaryApprovedBy(actorId);
            assignment.setSecondaryApprovedAt(startedAt);
        } else {
            assignment.setApprovalLevel("HEAD_NURSE");
        }
        guard.assignmentMapper.insert(assignment);
        return assignment.getId();
    }
    private void ensureDoctor(long encounterId, long doctorId, String role, Long actorId, LocalDateTime now) {
        Long existing = guard.doctorMapper.selectCount(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, encounterId)
                .eq(DoctorAssignmentEntity::getDoctorId, doctorId)
                .eq(DoctorAssignmentEntity::getRole, role)
                .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        if (existing != null && existing > 0) { return; }
        DoctorAssignmentEntity assignment = new DoctorAssignmentEntity();
        assignment.setVersion(0);
        assignment.setEncounterId(encounterId);
        assignment.setDoctorId(doctorId);
        assignment.setRole(role);
        assignment.setStatus("ACTIVE");
        assignment.setSource("MANUAL");
        assignment.setAssignedBy(actorId);
        assignment.setAssignedAt(now);
        assignment.setCreatedBy(actorId);
        assignment.setUpdatedBy(actorId);
        guard.doctorMapper.insert(assignment);
    }
    private Long handoverAttendingDoctor(TransferPlan plan, LocalDateTime now) {
        List<DoctorAssignmentEntity> current = guard.doctorMapper.selectList( new LambdaQueryWrapper<DoctorAssignmentEntity>()
                        .eq(DoctorAssignmentEntity::getEncounterId, plan.encounterId)
                        .eq(DoctorAssignmentEntity::getRole, "ATTENDING")
                        .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        for (DoctorAssignmentEntity previous : current) {
            previous.setStatus("ENDED");
            previous.setEndedAt(now);
            previous.setReason(EncounterPlacementGuard.clip("转床责任医生转交：" + plan.reason, 500));
            previous.setUpdatedBy(plan.actorId);
            if (guard.doctorMapper.updateById(previous) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict( "医生分配已被并发修改，请刷新后重试"); }
        }
        Long workload = guard.encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .in(InpatientEncounterEntity::getStatus, "PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE")
                .and(query -> query.eq(InpatientEncounterEntity::getAttendingDoctorId, plan.targetAttendingDoctorId)
                        .or()
                        .eq(InpatientEncounterEntity::getResidentDoctorId, plan.targetAttendingDoctorId)));
        DoctorAssignmentEntity assignment = new DoctorAssignmentEntity();
        assignment.setVersion(0);
        assignment.setEncounterId(plan.encounterId);
        assignment.setDoctorId(plan.targetAttendingDoctorId);
        assignment.setRole("ATTENDING");
        assignment.setStatus("ACTIVE");
        assignment.setSource(plan.recommendationId == null ? "MANUAL" : "AI_SUGGESTED");
        assignment.setRecommendationId(plan.recommendationId);
        assignment.setWorkloadSnapshot(workload == null ? 0 : workload.intValue());
        assignment.setReason(EncounterPlacementGuard.clip(plan.reason, 500));
        assignment.setAssignedBy(plan.actorId);
        assignment.setAssignedAt(now);
        assignment.setCreatedBy(plan.actorId);
        assignment.setUpdatedBy(plan.actorId);
        guard.doctorMapper.insert(assignment);
        return assignment.getId();
    }
    private void acceptTransferRecommendation(long recommendationId, long encounterId, Long resultId, Long actorId, LocalDateTime now) {
        AiRecommendationEntity recommendation = guard.requireUsableTransferRecommendation(recommendationId, encounterId);
        recommendation.setStatus("ACCEPTED");
        recommendation.setAcceptedResultId(resultId);
        recommendation.setAcceptedBy(actorId);
        recommendation.setAcceptedAt(now);
        recommendation.setUpdatedBy(actorId);
        if (recommendationMapper.updateById(recommendation) != 1) { throw DomainExceptions.ConcurrencyConflictException.versionConflict("推荐已被并发修改，请刷新后重试"); }
    }
    private <T> T write(java.util.function.Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) { throw new IllegalStateException("写事务没有返回结果"); }
        return result;
    }
    private String canonical(Object body) {
        try {
            return guard.objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
    private LocalDateTime parseAdmissionTime(String raw) {
        if (raw == null || raw.isBlank()) { return null; }
        try {
            return OffsetDateTime.parse(raw.trim())
                    .withOffsetSameInstant(ZoneOffset.UTC)
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MILLIS);
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("入院时间必须是 ISO-8601 时间");
        }
    }
    private static AuthenticatedActor currentActor(String userId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (userId != null && !userId.equals(actor.userId())) { throw new DomainExceptions.AccessDeniedForResourceException("操作者已变化"); }
        return actor;
    }
    private record AdmitPlan(long encounterId, String actorUserId, Long actorId, LocalDateTime admissionTime, Long attendingDoctorId, Long residentDoctorId, Long careLevelId, Long bedId, Long version, String gender) {
    }
    private record TransferPlan(long encounterId, String actorUserId, Long actorId, Long departmentId, Long wardId, Long roomId, Long bedId, String reason, Long version, Long targetAttendingDoctorId, Long recommendationId, String gender, Long targetDepartmentId) {
    }
}
