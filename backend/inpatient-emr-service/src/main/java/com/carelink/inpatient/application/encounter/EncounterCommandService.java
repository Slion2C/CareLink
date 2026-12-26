package com.carelink.inpatient.application.encounter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.admission.ActiveEncounterGuard;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.encounter.EncounterModels.AdmitEncounterRequest;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterModels.TransferEncounterRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class EncounterCommandService {

    private static final Set<String> HELD = Set.of("RESERVED", "ACTIVE");
    private static final List<String> BLOCKING_TABLES = List.of(
            "inpatient_order", "execution_task", "inpatient_charge_item", "emr_record");

    private final InpatientEncounterMapper encounterMapper;
    private final InpatientApplicationMapper applicationMapper;
    private final BedMapper bedMapper;
    private final BedAssignmentMapper assignmentMapper;
    private final DoctorAssignmentMapper doctorMapper;
    private final WardMapper wardMapper;
    private final RoomMapper roomMapper;
    private final CareLevelMapper careLevelMapper;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final JdbcTemplate jdbcTemplate;
    private final BedProperties bedProperties;
    private final AiRecommendationMapper recommendationMapper;
    private final TransactionTemplate transactionTemplate;
    private final AtomicInteger sequences = new AtomicInteger();
    private final String nodeToken;

    public EncounterCommandService(
            InpatientEncounterMapper encounterMapper,
            InpatientApplicationMapper applicationMapper,
            BedMapper bedMapper,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            WardMapper wardMapper,
            RoomMapper roomMapper,
            CareLevelMapper careLevelMapper,
            StaffPort staffPort,
            PatientPort patientPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager,
            JdbcTemplate jdbcTemplate,
            BedProperties bedProperties,
            AiRecommendationMapper recommendationMapper
    ) {
        this.encounterMapper = encounterMapper;
        this.applicationMapper = applicationMapper;
        this.bedMapper = bedMapper;
        this.assignmentMapper = assignmentMapper;
        this.doctorMapper = doctorMapper;
        this.wardMapper = wardMapper;
        this.roomMapper = roomMapper;
        this.careLevelMapper = careLevelMapper;
        this.staffPort = staffPort;
        this.patientPort = patientPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.jdbcTemplate = jdbcTemplate;
        this.bedProperties = bedProperties;
        this.recommendationMapper = recommendationMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }

    public Encounter admit(String encounterId, String idempotencyKey, AdmitEncounterRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.HEAD_NURSE, RoleCode.NURSE, RoleCode.ATTENDING, RoleCode.CHIEF);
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
        Long actorId = actorId(actor);
        return idempotencyGuard.execute(actor.userId(), "B-03:" + id, idempotencyKey, canonical(safe), () -> {
            InpatientEncounterEntity encounter = requireEncounter(id);
            if (!"PRE_ADMISSION".equals(encounter.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有预住院记录可以办理正式入院");
            }
            // 重复住院拦截：除本条预住院外患者不得另有未出院住院记录
            ActiveEncounterGuard.requireNoActiveEncounter(
                    encounterMapper, wardMapper, bedMapper, encounter.getPatientId(), encounter.getId());
            requireOptionalVersion(encounter.getVersion(), safe.version());
            if (attending != null) {
                requireDoctor(attending, encounter.getAdmittingDepartmentId());
            }
            if (resident != null) {
                requireDoctor(resident, encounter.getAdmittingDepartmentId());
            }
            if (careLevelId != null) {
                requireActiveCareLevel(careLevelId);
            }
            BedAssignmentEntity reserved = reservedMatch(id, bedId);
            if (bedId != null && (reserved == null || !Objects.equals(reserved.getBedId(), bedId))) {
                requireBedForAdmit(encounter, bedId, actor);
            } else if (reserved != null) {
                requireReservedPlacement(encounter, requireBed(reserved.getBedId()), actor);
            }
            AdmitPlan plan = new AdmitPlan(
                    id, actor.userId(), actorId, requestedTime, attending, resident, careLevelId, bedId, safe.version());
            return write(() -> admitInTransaction(plan));
        });
    }

    public Encounter transfer(String encounterId, String idempotencyKey, TransferEncounterRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = EncounterQueryService.requiredId(encounterId, "住院记录编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("转科转床内容不能为空");
        }
        String reason = AdmissionRules.reason(command.reason());
        AdmissionRules.requireVersion(command.version());
        Long departmentId = EncounterQueryService.optionalId(command.targetDepartmentId(), "目标科室编号");
        Long wardId = EncounterQueryService.optionalId(command.targetWardId(), "目标病区编号");
        Long roomId = EncounterQueryService.optionalId(command.targetRoomId(), "目标病房编号");
        Long bedId = EncounterQueryService.optionalId(command.targetBedId(), "目标床位编号");
        Long targetAttendingDoctorId = EncounterQueryService.optionalId(
                command.targetAttendingDoctorId(), "目标责任医生编号");
        Long recommendationId = EncounterQueryService.optionalId(command.recommendationId(), "推荐编号");
        if (departmentId == null && wardId == null && bedId == null) {
            throw new DomainExceptions.ValidationException("至少指定目标科室、目标病区或目标床位");
        }
        Long actorId = actorId(actor);
        return idempotencyGuard.execute(actor.userId(), "B-04:" + id, idempotencyKey, canonical(command), () -> {
            InpatientEncounterEntity encounter = requireEncounter(id);
            if (!"IN_HOSPITAL".equals(encounter.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有在院记录可以转科或转床");
            }
            requireOptionalVersion(encounter.getVersion(), command.version());
            if (departmentId != null) {
                requireActiveDepartment(departmentId);
            }
            if (bedId != null) {
                requireTransferBed(encounter, departmentId, wardId, roomId, bedId, actor);
            } else {
                if (wardId != null) {
                    requireWardForTransfer(wardId, departmentId, encounter.getAdmittingDepartmentId());
                }
                if (roomId != null) {
                    requireRoomForTransfer(roomId, wardId, encounter.getWardId());
                }
            }
            if (targetAttendingDoctorId != null) {
                requireTransferDoctor(targetAttendingDoctorId,
                        targetDepartment(encounter, departmentId, wardId, bedId));
            }
            if (recommendationId != null) {
                requireUsableTransferRecommendation(recommendationId, id);
            }
            TransferPlan plan = new TransferPlan(
                    id, actor.userId(), actorId, departmentId, wardId, roomId, bedId, reason, command.version(),
                    targetAttendingDoctorId, recommendationId);
            return write(() -> transferInTransaction(plan));
        });
    }

    public Encounter reissue(String encounterId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF);
        long id = EncounterQueryService.requiredId(encounterId, "住院记录编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("原因不能为空");
        }
        String reason = AdmissionRules.reason(command.reason());
        AdmissionRules.optionalVersion(command.version());
        String expected = blankToNull(command.expectedStatus());
        Long actorId = actorId(actor);
        return idempotencyGuard.execute(actor.userId(), "B-REISSUE:" + id, idempotencyKey, canonical(command), () -> {
            InpatientEncounterEntity encounter = requireEncounter(id);
            requireReissueAllowed(encounter, expected, command.version());
            if (blockingCount(id) > 0) {
                throw new DomainExceptions.StateConflictException("已有医嘱、执行、费用或病历，不能重发住院号");
            }
            ReissuePlan plan = new ReissuePlan(id, actorId, reason, expected, command.version());
            return write(() -> reissueInTransaction(plan));
        });
    }

    private Encounter admitInTransaction(AdmitPlan plan) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = requireEncounter(plan.encounterId);
        if (!"PRE_ADMISSION".equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有预住院记录可以办理正式入院");
        }
        ActiveEncounterGuard.requireNoActiveEncounter(
                encounterMapper, wardMapper, bedMapper, encounter.getPatientId(), encounter.getId());
        requireOptionalVersion(encounter.getVersion(), plan.version);
        LocalDateTime admissionTime = plan.admissionTime == null ? AdmissionRules.utcNow(clock) : plan.admissionTime;
        Long wardId = encounter.getWardId();
        Long roomId = encounter.getRoomId();
        Long bedId = encounter.getBedId();
        BedAssignmentEntity reserved = reservedMatch(plan.encounterId, plan.bedId);
        boolean activateReserved = reserved != null && (plan.bedId == null || Objects.equals(reserved.getBedId(), plan.bedId));
        if (activateReserved) {
            BedEntity bed = requireBed(reserved.getBedId());
            requireReservedPlacement(encounter, bed, currentActor(plan.actorUserId));
            occupyFrom(bed, "RESERVED", encounter.getId(), plan.actorId, admissionTime);
            activateAssignment(reserved, plan.actorId, admissionTime);
            wardId = bed.getWardId();
            roomId = bed.getRoomId();
            bedId = bed.getId();
        } else if (plan.bedId != null) {
            for (BedAssignmentEntity previous : reservedAssignments(plan.encounterId)) {
                releaseReserved(previous, plan.actorId, admissionTime);
            }
            sqlSession.clearCache();
            encounter = requireEncounter(plan.encounterId);
            BedEntity target = requireBedForAdmit(encounter, plan.bedId, currentActor(plan.actorUserId));
            boolean overflow = overflowBed(target);
            if (overflow && !currentActor(plan.actorUserId).hasRole(RoleCode.CHIEF)) {
                throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
            }
            occupyFrom(target, "AVAILABLE", encounter.getId(), plan.actorId, admissionTime);
            insertAssignment(encounter.getId(), target, "ADMISSION", "ACTIVE", null, plan.actorId, admissionTime, overflow);
            wardId = target.getWardId();
            roomId = target.getRoomId();
            bedId = target.getId();
        }
        if (plan.attendingDoctorId != null) {
            ensureDoctor(plan.encounterId, plan.attendingDoctorId, "ATTENDING", plan.actorId, admissionTime);
        }
        if (plan.residentDoctorId != null) {
            ensureDoctor(plan.encounterId, plan.residentDoctorId, "RESIDENT", plan.actorId, admissionTime);
        }
        updateAdmitted(encounter, plan, admissionTime, wardId, roomId, bedId);
        markApplicationAdmitted(encounter.getApplicationId(), plan.actorId);
        return reload(plan.encounterId);
    }

    private Encounter transferInTransaction(TransferPlan plan) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = requireEncounter(plan.encounterId);
        if (!"IN_HOSPITAL".equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院记录可以转科或转床");
        }
        requireOptionalVersion(encounter.getVersion(), plan.version);
        AuthenticatedActor actor = currentActor(plan.actorUserId);
        if (plan.departmentId != null) {
            requireActiveDepartment(plan.departmentId);
        }
        BedEntity target = null;
        if (plan.bedId != null) {
            target = requireTransferBed(encounter, plan.departmentId, plan.wardId, plan.roomId, plan.bedId, actor);
        } else {
            if (plan.wardId != null) {
                requireWardForTransfer(plan.wardId, plan.departmentId, encounter.getAdmittingDepartmentId());
            }
            if (plan.roomId != null) {
                requireRoomForTransfer(plan.roomId, plan.wardId, encounter.getWardId());
            }
        }
        if (plan.targetAttendingDoctorId != null) {
            requireTransferDoctor(plan.targetAttendingDoctorId,
                    targetDepartment(encounter, plan.departmentId, plan.wardId, plan.bedId));
        }
        if (plan.recommendationId != null) {
            requireUsableTransferRecommendation(plan.recommendationId, plan.encounterId);
        }
        LocalDateTime now = AdmissionRules.utcNow(clock);
        List<BedAssignmentEntity> active = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, plan.encounterId)
                .eq(BedAssignmentEntity::getStatus, "ACTIVE"));
        boolean released = !active.isEmpty();
        for (BedAssignmentEntity row : active) {
            releaseOccupied(row, plan.actorId, now, plan.reason);
        }
        sqlSession.clearCache();
        encounter = requireEncounter(plan.encounterId);
        Long departmentId = plan.departmentId;
        if (departmentId == null && target != null) {
            WardEntity targetWard = wardMapper.selectById(target.getWardId());
            departmentId = targetWard == null ? null : targetWard.getDepartmentId();
        }
        if (departmentId == null) {
            departmentId = encounter.getAdmittingDepartmentId();
        }
        Long wardId = encounter.getWardId();
        Long roomId = encounter.getRoomId();
        Long bedId = encounter.getBedId();
        Long bedAssignmentId = null;
        if (target != null) {
            target = requireTransferBed(encounter, plan.departmentId, plan.wardId, plan.roomId, plan.bedId, actor);
            boolean overflow = overflowBed(target);
            if (overflow && !actor.hasRole(RoleCode.CHIEF)) {
                throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
            }
            occupyFrom(target, "AVAILABLE", encounter.getId(), plan.actorId, now);
            bedAssignmentId = insertAssignment(encounter.getId(), target, "TRANSFER", "ACTIVE", plan.reason,
                    plan.actorId, now, overflow, plan.recommendationId);
            wardId = target.getWardId();
            roomId = target.getRoomId();
            bedId = target.getId();
        } else if (released) {
            wardId = plan.wardId == null ? wardId : plan.wardId;
            roomId = plan.roomId;
            bedId = null;
        } else {
            if (plan.wardId != null) {
                wardId = plan.wardId;
            }
            if (plan.roomId != null) {
                roomId = plan.roomId;
            }
        }
        updateTransferred(encounter, plan.actorId, now, departmentId, wardId, roomId, bedId,
                released && target == null, plan.targetAttendingDoctorId);
        Long doctorAssignmentId = null;
        if (plan.targetAttendingDoctorId != null) {
            doctorAssignmentId = handoverAttendingDoctor(plan, now);
        }
        if (plan.recommendationId != null) {
            acceptTransferRecommendation(plan.recommendationId, plan.encounterId,
                    doctorAssignmentId != null ? doctorAssignmentId : bedAssignmentId, plan.actorId, now);
        }
        return reload(plan.encounterId);
    }

    private Encounter reissueInTransaction(ReissuePlan plan) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = requireEncounter(plan.encounterId);
        requireReissueAllowed(encounter, plan.expectedStatus, plan.version);
        if (blockingCount(plan.encounterId) > 0) {
            throw new DomainExceptions.StateConflictException("已有医嘱、执行、费用或病历，不能重发住院号");
        }
        Long others = encounterMapper.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getApplicationId, encounter.getApplicationId())
                .ne(InpatientEncounterEntity::getStatus, "CANCELLED")
                .ne(InpatientEncounterEntity::getId, encounter.getId()));
        if (others != null && others > 0) {
            throw new DomainExceptions.StateConflictException("该申请已有其他有效住院记录");
        }
        InpatientApplicationEntity application = requireApplication(encounter.getApplicationId());
        InpatientEncounterEntity created = copyEncounter(encounter, plan.actorId);
        cancelOriginal(encounter, created.getId(), plan.reason, plan.actorId);
        pointApplication(application, created.getId(), plan.actorId);
        migrateReferences(encounter.getId(), created.getId(), plan.actorId);
        return reload(created.getId());
    }

    private InpatientEncounterEntity copyEncounter(InpatientEncounterEntity source, Long actorId) {
        InpatientEncounterEntity created = new InpatientEncounterEntity();
        created.setVersion(0);
        created.setApplicationId(source.getApplicationId());
        created.setPatientId(source.getPatientId());
        created.setSourceVisitId(source.getSourceVisitId());
        created.setSourceRegistrationId(source.getSourceRegistrationId());
        created.setAdmittingDepartmentId(source.getAdmittingDepartmentId());
        created.setWardId(source.getWardId());
        created.setRoomId(source.getRoomId());
        created.setBedId(source.getBedId());
        created.setAttendingDoctorId(source.getAttendingDoctorId());
        created.setResidentDoctorId(source.getResidentDoctorId());
        created.setPrimaryNurseId(source.getPrimaryNurseId());
        created.setCareLevelId(source.getCareLevelId());
        created.setAdmissionType(source.getAdmissionType() == null ? "ELECTIVE" : source.getAdmissionType());
        created.setAdmissionDiagnosisCode(source.getAdmissionDiagnosisCode());
        created.setAdmissionDiagnosisName(source.getAdmissionDiagnosisName());
        created.setStatus(source.getStatus());
        created.setAdmissionTime(source.getAdmissionTime());
        created.setInsuranceType(source.getInsuranceType());
        created.setSeverity(source.getSeverity() == null ? "STABLE" : source.getSeverity());
        created.setCreatedBy(actorId);
        created.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(
                () -> {
                    created.setId(null);
                    created.setInpatientNo(AdmissionRules.inpatientNo(
                            clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> encounterMapper.insert(created),
                created::getInpatientNo,
                "住院号已存在",
                "住院记录写入冲突"
        );
        return created;
    }

    private void cancelOriginal(InpatientEncounterEntity encounter, long newId, String reason, Long actorId) {
        LocalDateTime now = AdmissionRules.utcNow(clock);
        int rows = encounterMapper.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getStatus, "CANCELLED")
                .set(InpatientEncounterEntity::getReplacedByEncounterId, newId)
                .set(InpatientEncounterEntity::getReissueReason, reason)
                .set(InpatientEncounterEntity::getCloseReason, clip(reason, 255))
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1)
                .setSql("bed_id = NULL")
                .setSql("room_id = NULL"));
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    private void pointApplication(InpatientApplicationEntity application, long newId, Long actorId) {
        LocalDateTime now = AdmissionRules.utcNow(clock);
        int rows = applicationMapper.update(null, new LambdaUpdateWrapper<InpatientApplicationEntity>()
                .eq(InpatientApplicationEntity::getId, application.getId())
                .eq(InpatientApplicationEntity::getVersion, application.getVersion())
                .set(InpatientApplicationEntity::getCurrentEncounterId, newId)
                .set(InpatientApplicationEntity::getUpdatedBy, actorId)
                .set(InpatientApplicationEntity::getUpdatedAt, now)
                .set(InpatientApplicationEntity::getVersion, application.getVersion() + 1));
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院申请已被并发修改，请刷新后重试");
        }
    }

    private void migrateReferences(long oldId, long newId, Long actorId) {
        LocalDateTime now = AdmissionRules.utcNow(clock);
        List<BedEntity> beds = bedMapper.selectList(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getCurrentEncounterId, oldId));
        for (BedEntity bed : beds) {
            int rows = bedMapper.update(null, new LambdaUpdateWrapper<BedEntity>()
                    .eq(BedEntity::getId, bed.getId())
                    .eq(BedEntity::getVersion, bed.getVersion())
                    .set(BedEntity::getCurrentEncounterId, newId)
                    .set(BedEntity::getUpdatedBy, actorId)
                    .set(BedEntity::getUpdatedAt, now)
                    .set(BedEntity::getVersion, bed.getVersion() + 1));
            if (rows != 1) {
                throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被并发修改，请刷新后重试");
            }
        }
        List<BedAssignmentEntity> assignments = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, oldId)
                .in(BedAssignmentEntity::getStatus, HELD));
        for (BedAssignmentEntity row : assignments) {
            row.setEncounterId(newId);
            row.setUpdatedBy(actorId);
            if (assignmentMapper.updateById(row) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试");
            }
        }
        List<DoctorAssignmentEntity> doctors = doctorMapper.selectList(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, oldId)
                .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        for (DoctorAssignmentEntity row : doctors) {
            row.setEncounterId(newId);
            row.setUpdatedBy(actorId);
            if (doctorMapper.updateById(row) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
            }
        }
    }

    private void updateAdmitted(
            InpatientEncounterEntity encounter,
            AdmitPlan plan,
            LocalDateTime admissionTime,
            Long wardId,
            Long roomId,
            Long bedId
    ) {
        LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getStatus, "IN_HOSPITAL")
                .set(InpatientEncounterEntity::getAdmissionTime, admissionTime)
                .set(InpatientEncounterEntity::getUpdatedBy, plan.actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, admissionTime)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
        if (plan.attendingDoctorId != null) {
            update.set(InpatientEncounterEntity::getAttendingDoctorId, plan.attendingDoctorId);
        }
        if (plan.residentDoctorId != null) {
            update.set(InpatientEncounterEntity::getResidentDoctorId, plan.residentDoctorId);
        }
        if (plan.careLevelId != null) {
            update.set(InpatientEncounterEntity::getCareLevelId, plan.careLevelId);
        }
        if (bedId != null) {
            update.set(InpatientEncounterEntity::getWardId, wardId)
                    .set(InpatientEncounterEntity::getRoomId, roomId)
                    .set(InpatientEncounterEntity::getBedId, bedId);
        }
        if (encounterMapper.update(null, update) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    private void updateTransferred(
            InpatientEncounterEntity encounter,
            Long actorId,
            LocalDateTime now,
            Long departmentId,
            Long wardId,
            Long roomId,
            Long bedId,
            boolean clearBed,
            Long attendingDoctorId
    ) {
        LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getAdmittingDepartmentId, departmentId)
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
        if (clearBed) {
            if (wardId == null) {
                update.setSql("ward_id = NULL");
            } else {
                update.set(InpatientEncounterEntity::getWardId, wardId);
            }
            update.setSql("room_id = NULL").setSql("bed_id = NULL");
        } else {
            if (wardId == null) {
                update.setSql("ward_id = NULL");
            } else {
                update.set(InpatientEncounterEntity::getWardId, wardId);
            }
            if (roomId == null) {
                update.setSql("room_id = NULL");
            } else {
                update.set(InpatientEncounterEntity::getRoomId, roomId);
            }
            if (bedId == null) {
                update.setSql("bed_id = NULL");
            } else {
                update.set(InpatientEncounterEntity::getBedId, bedId);
            }
        }
        if (attendingDoctorId != null) {
            update.set(InpatientEncounterEntity::getAttendingDoctorId, attendingDoctorId);
        }
        if (encounterMapper.update(null, update) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    private void markApplicationAdmitted(Long applicationId, Long actorId) {
        if (applicationId == null) {
            return;
        }
        sqlSession.clearCache();
        InpatientApplicationEntity application = applicationMapper.selectById(applicationId);
        if (application == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        if (!"ACCEPTED".equals(application.getStatus()) && !"WAIT_BED".equals(application.getStatus())) {
            return;
        }
        LocalDateTime now = AdmissionRules.utcNow(clock);
        int rows = applicationMapper.update(null, new LambdaUpdateWrapper<InpatientApplicationEntity>()
                .eq(InpatientApplicationEntity::getId, application.getId())
                .eq(InpatientApplicationEntity::getVersion, application.getVersion())
                .set(InpatientApplicationEntity::getStatus, "ADMITTED")
                .set(InpatientApplicationEntity::getUpdatedBy, actorId)
                .set(InpatientApplicationEntity::getUpdatedAt, now)
                .set(InpatientApplicationEntity::getVersion, application.getVersion() + 1));
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院申请已被并发修改，请刷新后重试");
        }
    }

    private void occupyFrom(BedEntity bed, String expectedStatus, long encounterId, Long actorId, LocalDateTime now) {
        int rows = bedMapper.update(null, new LambdaUpdateWrapper<BedEntity>()
                .eq(BedEntity::getId, bed.getId())
                .eq(BedEntity::getVersion, bed.getVersion())
                .eq(BedEntity::getStatus, expectedStatus)
                .set(BedEntity::getStatus, "OCCUPIED")
                .set(BedEntity::getCurrentEncounterId, encounterId)
                .set(BedEntity::getUpdatedBy, actorId)
                .set(BedEntity::getUpdatedAt, now)
                .set(BedEntity::getVersion, bed.getVersion() + 1)
                .setSql("cleaning_until = NULL"));
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
    }

    private void activateAssignment(BedAssignmentEntity assignment, Long actorId, LocalDateTime admissionTime) {
        assignment.setStatus("ACTIVE");
        assignment.setStartedAt(admissionTime);
        assignment.setUpdatedBy(actorId);
        if (assignmentMapper.updateById(assignment) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试");
        }
    }

    private void releaseReserved(BedAssignmentEntity assignment, Long actorId, LocalDateTime now) {
        BedEntity bed = assignment.getBedId() == null ? null : bedMapper.selectById(assignment.getBedId());
        assignment.setStatus("RELEASED");
        assignment.setEndedAt(now);
        assignment.setEndedBy(actorId);
        assignment.setReason("入院换床释放原预留");
        assignment.setUpdatedBy(actorId);
        if (assignmentMapper.updateById(assignment) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试");
        }
        if (bed != null) {
            clearBed(bed, "AVAILABLE", null, actorId, now);
        }
    }

    private void releaseOccupied(BedAssignmentEntity assignment, Long actorId, LocalDateTime now, String reason) {
        BedEntity bed = assignment.getBedId() == null ? null : bedMapper.selectById(assignment.getBedId());
        assignment.setStatus("RELEASED");
        assignment.setEndedAt(now);
        assignment.setEndedBy(actorId);
        assignment.setReason(reason);
        assignment.setUpdatedBy(actorId);
        if (assignmentMapper.updateById(assignment) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试");
        }
        if (bed != null) {
            clearBed(bed, "CLEANING", now.plusMinutes(30), actorId, now);
        }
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
        if (cleaningUntil == null) {
            update.setSql("cleaning_until = NULL");
        } else {
            update.set(BedEntity::getCleaningUntil, cleaningUntil);
        }
        if (bedMapper.update(null, update) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被并发修改，请刷新后重试");
        }
    }

    private Long insertAssignment(
            long encounterId,
            BedEntity bed,
            String assignmentType,
            String status,
            String reason,
            Long actorId,
            LocalDateTime startedAt,
            boolean overflow
    ) {
        return insertAssignment(encounterId, bed, assignmentType, status, reason, actorId, startedAt, overflow, null);
    }

    private Long insertAssignment(
            long encounterId,
            BedEntity bed,
            String assignmentType,
            String status,
            String reason,
            Long actorId,
            LocalDateTime startedAt,
            boolean overflow,
            Long recommendationId
    ) {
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
        assignmentMapper.insert(assignment);
        return assignment.getId();
    }

    private void ensureDoctor(long encounterId, long doctorId, String role, Long actorId, LocalDateTime now) {
        Long existing = doctorMapper.selectCount(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, encounterId)
                .eq(DoctorAssignmentEntity::getDoctorId, doctorId)
                .eq(DoctorAssignmentEntity::getRole, role)
                .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        if (existing != null && existing > 0) {
            return;
        }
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
        doctorMapper.insert(assignment);
    }

    private BedAssignmentEntity reservedMatch(long encounterId, Long bedId) {
        List<BedAssignmentEntity> reserved = reservedAssignments(encounterId);
        if (bedId != null) {
            for (BedAssignmentEntity row : reserved) {
                if (Objects.equals(row.getBedId(), bedId)) {
                    return row;
                }
            }
            return null;
        }
        return reserved.isEmpty() ? null : reserved.get(0);
    }

    private List<BedAssignmentEntity> reservedAssignments(long encounterId) {
        return assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .eq(BedAssignmentEntity::getStatus, "RESERVED")
                .orderByDesc(BedAssignmentEntity::getId));
    }

    private void requireReservedPlacement(InpatientEncounterEntity encounter, BedEntity bed, AuthenticatedActor actor) {
        if (!"RESERVED".equals(bed.getStatus())) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        WardEntity ward = requireActiveWard(bed.getWardId());
        RoomEntity room = requireActiveRoom(bed.getRoomId());
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        requireGender(encounter, room);
        requireIsolation(encounter, ward, room);
        if (overflowBed(bed) && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
    }

    private BedEntity requireBedForAdmit(InpatientEncounterEntity encounter, long bedId, AuthenticatedActor actor) {
        BedEntity bed = requireBed(bedId);
        if (!bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        WardEntity ward = requireActiveWard(bed.getWardId());
        RoomEntity room = requireActiveRoom(bed.getRoomId());
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        requireGender(encounter, room);
        requireIsolation(encounter, ward, room);
        if (overflowBed(bed) && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        return bed;
    }

    private BedEntity requireTransferBed(
            InpatientEncounterEntity encounter,
            Long departmentId,
            Long wardId,
            Long roomId,
            long bedId,
            AuthenticatedActor actor
    ) {
        if (Objects.equals(encounter.getBedId(), bedId)) {
            throw new DomainExceptions.StateConflictException("目标床位与当前床位相同");
        }
        BedEntity bed = requireBed(bedId);
        if (!bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位不可用");
        }
        WardEntity ward = requireActiveWard(bed.getWardId());
        RoomEntity room = requireActiveRoom(bed.getRoomId());
        if (wardId != null && !Objects.equals(bed.getWardId(), wardId)) {
            throw new DomainExceptions.StateConflictException("床位不属于目标病区");
        }
        if (roomId != null && !Objects.equals(bed.getRoomId(), roomId)) {
            throw new DomainExceptions.StateConflictException("床位不属于目标病房");
        }
        if (departmentId != null && !Objects.equals(ward.getDepartmentId(), departmentId)) {
            throw new DomainExceptions.StateConflictException("床位不属于目标科室");
        }
        requireGender(encounter, room);
        requireIsolation(encounter, ward, room);
        if (overflowBed(bed) && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        return bed;
    }

    /** 目标科室：显式 targetDepartmentId，或目标床病区科室，或目标病区科室，或当前科室。 */
    private Long targetDepartment(
            InpatientEncounterEntity encounter,
            Long departmentId,
            Long wardId,
            Long bedId
    ) {
        if (departmentId != null) {
            return departmentId;
        }
        if (bedId != null) {
            BedEntity bed = bedMapper.selectById(bedId);
            WardEntity ward = bed == null || bed.getWardId() == null ? null : wardMapper.selectById(bed.getWardId());
            if (ward != null && ward.getDepartmentId() != null) {
                return ward.getDepartmentId();
            }
        }
        if (wardId != null) {
            WardEntity ward = wardMapper.selectById(wardId);
            if (ward != null && ward.getDepartmentId() != null) {
                return ward.getDepartmentId();
            }
        }
        return encounter.getAdmittingDepartmentId();
    }

    private void requireTransferDoctor(long doctorId, Long departmentId) {
        StaffPort.DoctorBrief doctor;
        try {
            doctor = staffPort.getDoctor(
                    Long.toString(doctorId),
                    departmentId == null ? null : Long.toString(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("目标责任医生未启用或不属于目标科室");
        }
        if (doctor == null || !"ACTIVE".equals(doctor.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("目标责任医生未启用或不属于目标科室");
        }
        if (departmentId != null && doctor.departments() != null && !doctor.departments().isEmpty()
                && doctor.departments().stream()
                        .noneMatch(dept -> dept != null && Long.toString(departmentId).equals(dept.departmentId()))) {
            throw new DomainExceptions.AccessDeniedForResourceException("目标责任医生未启用或不属于目标科室");
        }
    }

    private AiRecommendationEntity requireUsableTransferRecommendation(long id, long encounterId) {
        sqlSession.clearCache();
        AiRecommendationEntity entity = recommendationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("推荐不存在");
        }
        if (!Objects.equals(entity.getEncounterId(), encounterId)
                || !"BED_TRANSFER".equals(entity.getRecommendationType())) {
            throw new DomainExceptions.StateConflictException("推荐不属于当前住院记录");
        }
        if (!"GENERATED".equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException("推荐不可采纳");
        }
        if (entity.getExpiresAt() != null
                && !entity.getExpiresAt().isAfter(AdmissionRules.utcNow(clock))) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }

    /** 责任医生转交：结束旧 ATTENDING 分配、插入新 ACTIVE 分配（reason 作审计）。 */
    private Long handoverAttendingDoctor(TransferPlan plan, LocalDateTime now) {
        List<DoctorAssignmentEntity> current = doctorMapper.selectList(
                new LambdaQueryWrapper<DoctorAssignmentEntity>()
                        .eq(DoctorAssignmentEntity::getEncounterId, plan.encounterId)
                        .eq(DoctorAssignmentEntity::getRole, "ATTENDING")
                        .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        for (DoctorAssignmentEntity previous : current) {
            previous.setStatus("ENDED");
            previous.setEndedAt(now);
            previous.setReason(clip("转床责任医生转交：" + plan.reason, 500));
            previous.setUpdatedBy(plan.actorId);
            if (doctorMapper.updateById(previous) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict(
                        "医生分配已被并发修改，请刷新后重试");
            }
        }
        Long workload = encounterMapper.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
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
        assignment.setReason(clip(plan.reason, 500));
        assignment.setAssignedBy(plan.actorId);
        assignment.setAssignedAt(now);
        assignment.setCreatedBy(plan.actorId);
        assignment.setUpdatedBy(plan.actorId);
        doctorMapper.insert(assignment);
        return assignment.getId();
    }

    private void acceptTransferRecommendation(
            long recommendationId,
            long encounterId,
            Long resultId,
            Long actorId,
            LocalDateTime now
    ) {
        AiRecommendationEntity recommendation = requireUsableTransferRecommendation(recommendationId, encounterId);
        recommendation.setStatus("ACCEPTED");
        recommendation.setAcceptedResultId(resultId);
        recommendation.setAcceptedBy(actorId);
        recommendation.setAcceptedAt(now);
        recommendation.setUpdatedBy(actorId);
        if (recommendationMapper.updateById(recommendation) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("推荐已被并发修改，请刷新后重试");
        }
    }

    private void requireWardForTransfer(long wardId, Long departmentId, Long currentDepartmentId) {
        WardEntity ward = requireActiveWard(wardId);
        Long expected = departmentId == null ? currentDepartmentId : departmentId;
        if (!Objects.equals(ward.getDepartmentId(), expected)) {
            throw new DomainExceptions.StateConflictException("目标病区不属于目标科室");
        }
    }

    private void requireRoomForTransfer(long roomId, Long wardId, Long currentWardId) {
        RoomEntity room = requireActiveRoom(roomId);
        Long expectedWard = wardId == null ? currentWardId : wardId;
        if (expectedWard != null && !Objects.equals(room.getWardId(), expectedWard)) {
            throw new DomainExceptions.StateConflictException("目标病房不属于目标病区");
        }
    }

    private WardEntity requireActiveWard(Long wardId) {
        if (wardId == null) {
            throw new DomainExceptions.StateConflictException("床位所属病区不可用");
        }
        WardEntity ward = wardMapper.selectById(wardId);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        if (!"ACTIVE".equals(ward.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        return ward;
    }

    private RoomEntity requireActiveRoom(Long roomId) {
        if (roomId == null) {
            throw new DomainExceptions.StateConflictException("床位所属病房不可用");
        }
        RoomEntity room = roomMapper.selectById(roomId);
        if (room == null) {
            throw new DomainExceptions.ResourceNotFoundException("病房不存在");
        }
        if (!"ACTIVE".equals(room.getStatus())) {
            throw new DomainExceptions.StateConflictException("病房未启用");
        }
        return room;
    }

    private void requireGender(InpatientEncounterEntity encounter, RoomEntity room) {
        String gender = patientGender(encounter);
        String restriction = room.getGenderRestriction();
        if ("M".equals(gender) && "FEMALE".equals(restriction)) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
        if ("F".equals(gender) && "MALE".equals(restriction)) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
    }

    private void requireIsolation(InpatientEncounterEntity encounter, WardEntity ward, RoomEntity room) {
        InpatientApplicationEntity application = applicationMapper.selectById(encounter.getApplicationId());
        boolean required = application != null && application.getIsolationRequired() != null && application.getIsolationRequired() != 0;
        if (!required) {
            return;
        }
        boolean wardOk = ward.getIsolationSupported() != null && ward.getIsolationSupported() != 0;
        boolean roomOk = room.getIsolationLevel() != null && !"NONE".equals(room.getIsolationLevel());
        if (!wardOk || !roomOk) {
            throw new DomainExceptions.StateConflictException("床位不满足隔离约束");
        }
        String wanted = application.getIsolationType();
        if (wanted != null && !wanted.isBlank() && !wanted.equals(room.getIsolationLevel())) {
            throw new DomainExceptions.StateConflictException("床位不满足隔离约束");
        }
    }

    private boolean bedFree(BedEntity bed) {
        return bed != null
                && "AVAILABLE".equals(bed.getStatus())
                && (bed.getLocked() == null || bed.getLocked() == 0)
                && bed.getArchivedAt() == null;
    }

    private boolean overflowBed(BedEntity bed) {
        if (bed.getAddedBed() == null || bed.getAddedBed() == 0) {
            return false;
        }
        return BedApprovalMarks.marked(bed.getRemark()) || tempBedCount(bed.getWardId()) > tempBedLimit();
    }

    private int tempBedCount(Long wardId) {
        if (wardId == null) {
            return 0;
        }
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

    private String patientGender(InpatientEncounterEntity encounter) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(
                EncounterModels.text(encounter.getPatientId()),
                new PatientAccessContext(
                        PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                        null,
                        EncounterModels.text(encounter.getId()),
                        null
                )
        );
        if (patient == null) {
            throw new DomainExceptions.ResourceNotFoundException("患者不存在");
        }
        return patient.gender();
    }

    private void requireDoctor(long doctorId, Long departmentId) {
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(
                Long.toString(doctorId),
                departmentId == null ? null : Long.toString(departmentId)
        );
        if (doctor == null || !"ACTIVE".equals(doctor.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用或不属于收治科室");
        }
    }

    private void requireActiveCareLevel(long careLevelId) {
        CareLevelEntity level = careLevelMapper.selectById(careLevelId);
        if (level == null) {
            throw new DomainExceptions.ResourceNotFoundException("护理级别不存在");
        }
        if (!"ACTIVE".equals(level.getStatus())) {
            throw new DomainExceptions.StateConflictException("护理级别未启用");
        }
    }

    private void requireActiveDepartment(long departmentId) {
        StaffPort.DepartmentBrief department = staffPort.getDepartment(Long.toString(departmentId));
        if (department == null || !department.enabled()) {
            throw new DomainExceptions.StateConflictException("目标科室未启用");
        }
    }

    private void requireReissueAllowed(InpatientEncounterEntity encounter, String expectedStatus, Long version) {
        if (!"PRE_ADMISSION".equals(encounter.getStatus()) && !"IN_HOSPITAL".equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前状态不能重发住院号");
        }
        if (expectedStatus != null && !expectedStatus.equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("住院状态与预期不一致");
        }
        requireOptionalVersion(encounter.getVersion(), version);
    }

    private int blockingCount(long encounterId) {
        for (String table : BLOCKING_TABLES) {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE encounter_id = ?",
                    Integer.class,
                    encounterId
            );
            if (count != null && count > 0) {
                return count;
            }
        }
        return 0;
    }

    private BedEntity requireBed(long bedId) {
        BedEntity bed = bedMapper.selectById(bedId);
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        return bed;
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity entity = encounterMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return entity;
    }

    private InpatientApplicationEntity requireApplication(Long id) {
        InpatientApplicationEntity entity = id == null ? null : applicationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        return entity;
    }

    private Encounter reload(long id) {
        sqlSession.clearCache();
        InpatientEncounterEntity entity = requireEncounter(id);
        // 写操作回包同样带展示姓名，避免前端用回包覆盖列表行后姓名消失。
        DisplayNameResolver names = new DisplayNameResolver(staffPort, patientPort);
        return EncounterModels.toEncounter(entity).withDisplayNames(
                names.patientName(EncounterModels.text(entity.getPatientId()),
                        new PatientAccessContext(
                                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null,
                                EncounterModels.text(entity.getId()), null)),
                names.doctorName(EncounterModels.text(entity.getAttendingDoctorId())),
                names.doctorName(EncounterModels.text(entity.getResidentDoctorId())),
                names.nurseName(EncounterModels.text(entity.getPrimaryNurseId())));
    }

    private <T> T write(java.util.function.Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private LocalDateTime parseAdmissionTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.trim())
                    .withOffsetSameInstant(ZoneOffset.UTC)
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MILLIS);
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("入院时间必须是 ISO-8601 时间");
        }
    }

    private static void requireOptionalVersion(Integer current, Long expected) {
        if (expected == null) {
            return;
        }
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, expected)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    private static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            throw new DomainExceptions.ValidationException("操作者编号不能为空");
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("操作者编号格式错误");
        }
    }

    private static AuthenticatedActor currentActor(String userId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (userId != null && !userId.equals(actor.userId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("操作者已变化");
        }
        return actor;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    private record AdmitPlan(
            long encounterId,
            String actorUserId,
            Long actorId,
            LocalDateTime admissionTime,
            Long attendingDoctorId,
            Long residentDoctorId,
            Long careLevelId,
            Long bedId,
            Long version
    ) {
    }

    private record TransferPlan(
            long encounterId,
            String actorUserId,
            Long actorId,
            Long departmentId,
            Long wardId,
            Long roomId,
            Long bedId,
            String reason,
            Long version,
            Long targetAttendingDoctorId,
            Long recommendationId
    ) {
    }

    private record ReissuePlan(
            long encounterId,
            Long actorId,
            String reason,
            String expectedStatus,
            Long version
    ) {
    }
}
