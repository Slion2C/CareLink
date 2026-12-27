package com.carelink.inpatient.application.encounter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.config.BedApprovalMarks;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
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
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

@Component
public class EncounterPlacementGuard {

    final InpatientEncounterRepository encounterRepository;
    final InpatientApplicationMapper applicationMapper;
    final BedRepository bedRepository;
    final BedAssignmentMapper assignmentMapper;
    final DoctorAssignmentMapper doctorMapper;
    final WardRepository wardRepository;
    final RoomMapper roomMapper;
    final CareLevelMapper careLevelMapper;
    final StaffPort staffPort;
    final PatientPort patientPort;
    final IdempotencyGuard idempotencyGuard;
    final ObjectMapper objectMapper;
    final SqlSession sqlSession;
    final Clock clock;
    final BedProperties bedProperties;
    final AiRecommendationMapper recommendationMapper;

    public EncounterPlacementGuard(
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            BedRepository bedRepository,
            BedAssignmentMapper assignmentMapper,
            DoctorAssignmentMapper doctorMapper,
            WardRepository wardRepository,
            RoomMapper roomMapper,
            CareLevelMapper careLevelMapper,
            StaffPort staffPort,
            PatientPort patientPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            BedProperties bedProperties,
            AiRecommendationMapper recommendationMapper
    ) {
        this.encounterRepository = encounterRepository;
        this.applicationMapper = applicationMapper;
        this.bedRepository = bedRepository;
        this.assignmentMapper = assignmentMapper;
        this.doctorMapper = doctorMapper;
        this.wardRepository = wardRepository;
        this.roomMapper = roomMapper;
        this.careLevelMapper = careLevelMapper;
        this.staffPort = staffPort;
        this.patientPort = patientPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.bedProperties = bedProperties;
        this.recommendationMapper = recommendationMapper;
    }

    BedAssignmentEntity reservedMatch(long encounterId, Long bedId) {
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

    List<BedAssignmentEntity> reservedAssignments(long encounterId) {
        return assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .eq(BedAssignmentEntity::getStatus, "RESERVED")
                .orderByDesc(BedAssignmentEntity::getId));
    }

    void requireReservedPlacement(InpatientEncounterEntity encounter, BedEntity bed, AuthenticatedActor actor) {
        requireReservedPlacement(encounter, bed, actor, patientGender(encounter));
    }

    /** 事务内本地复核版：性别用事务外预查结果，不调远程 Port。 */
    void requireReservedPlacement(InpatientEncounterEntity encounter, BedEntity bed, AuthenticatedActor actor,
            String gender) {
        if (!"RESERVED".equals(bed.getStatus())) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        WardEntity ward = requireActiveWard(bed.getWardId());
        RoomEntity room = requireActiveRoom(bed.getRoomId());
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        requireGender(room, gender);
        requireIsolation(encounter, ward, room);
        if (overflowBed(bed) && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
    }

    BedEntity requireBedForAdmit(InpatientEncounterEntity encounter, long bedId, AuthenticatedActor actor) {
        return requireBedForAdmit(encounter, bedId, actor, patientGender(encounter));
    }

    BedEntity requireBedForAdmit(InpatientEncounterEntity encounter, long bedId, AuthenticatedActor actor,
            String gender) {
        BedEntity bed = requireBed(bedId);
        if (!bedFree(bed)) {
            throw DomainExceptions.ConcurrencyConflictException.bedConflict("床位已被占用");
        }
        WardEntity ward = requireActiveWard(bed.getWardId());
        RoomEntity room = requireActiveRoom(bed.getRoomId());
        if (!Objects.equals(ward.getDepartmentId(), encounter.getAdmittingDepartmentId())) {
            throw new DomainExceptions.StateConflictException("床位不属于住院科室");
        }
        requireGender(room, gender);
        requireIsolation(encounter, ward, room);
        if (overflowBed(bed) && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        return bed;
    }

    BedEntity requireTransferBed(
            InpatientEncounterEntity encounter,
            Long departmentId,
            Long wardId,
            Long roomId,
            long bedId,
            AuthenticatedActor actor
    ) {
        return requireTransferBed(encounter, departmentId, wardId, roomId, bedId, actor, patientGender(encounter));
    }

    BedEntity requireTransferBed(
            InpatientEncounterEntity encounter,
            Long departmentId,
            Long wardId,
            Long roomId,
            long bedId,
            AuthenticatedActor actor,
            String gender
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
        requireGender(room, gender);
        requireIsolation(encounter, ward, room);
        if (overflowBed(bed) && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("超上限加床只有主任医师可以分配");
        }
        return bed;
    }

    /** 目标科室：显式 targetDepartmentId，或目标床病区科室，或目标病区科室，或当前科室。 */
    Long targetDepartment(
            InpatientEncounterEntity encounter,
            Long departmentId,
            Long wardId,
            Long bedId
    ) {
        if (departmentId != null) {
            return departmentId;
        }
        if (bedId != null) {
            BedEntity bed = bedRepository.selectById(bedId);
            WardEntity ward = bed == null || bed.getWardId() == null ? null : wardRepository.selectById(bed.getWardId());
            if (ward != null && ward.getDepartmentId() != null) {
                return ward.getDepartmentId();
            }
        }
        if (wardId != null) {
            WardEntity ward = wardRepository.selectById(wardId);
            if (ward != null && ward.getDepartmentId() != null) {
                return ward.getDepartmentId();
            }
        }
        return encounter.getAdmittingDepartmentId();
    }

    void requireTransferDoctor(long doctorId, Long departmentId) {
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

    AiRecommendationEntity requireUsableTransferRecommendation(long id, long encounterId) {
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

    void requireWardForTransfer(long wardId, Long departmentId, Long currentDepartmentId) {
        WardEntity ward = requireActiveWard(wardId);
        Long expected = departmentId == null ? currentDepartmentId : departmentId;
        if (!Objects.equals(ward.getDepartmentId(), expected)) {
            throw new DomainExceptions.StateConflictException("目标病区不属于目标科室");
        }
    }

    void requireRoomForTransfer(long roomId, Long wardId, Long currentWardId) {
        RoomEntity room = requireActiveRoom(roomId);
        Long expectedWard = wardId == null ? currentWardId : wardId;
        if (expectedWard != null && !Objects.equals(room.getWardId(), expectedWard)) {
            throw new DomainExceptions.StateConflictException("目标病房不属于目标病区");
        }
    }

    WardEntity requireActiveWard(Long wardId) {
        if (wardId == null) {
            throw new DomainExceptions.StateConflictException("床位所属病区不可用");
        }
        WardEntity ward = wardRepository.selectById(wardId);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        if (!"ACTIVE".equals(ward.getStatus())) {
            throw new DomainExceptions.StateConflictException("病区未启用");
        }
        return ward;
    }

    RoomEntity requireActiveRoom(Long roomId) {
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

    void requireGender(RoomEntity room, String gender) {
        String restriction = room.getGenderRestriction();
        if ("M".equals(gender) && "FEMALE".equals(restriction)) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
        if ("F".equals(gender) && "MALE".equals(restriction)) {
            throw new DomainExceptions.StateConflictException("床位不满足患者性别约束");
        }
    }

    void requireIsolation(InpatientEncounterEntity encounter, WardEntity ward, RoomEntity room) {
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

    boolean bedFree(BedEntity bed) {
        return bed != null
                && "AVAILABLE".equals(bed.getStatus())
                && (bed.getLocked() == null || bed.getLocked() == 0)
                && bed.getArchivedAt() == null;
    }

    boolean overflowBed(BedEntity bed) {
        if (bed.getAddedBed() == null || bed.getAddedBed() == 0) {
            return false;
        }
        return BedApprovalMarks.marked(bed.getRemark()) || tempBedCount(bed.getWardId()) > tempBedLimit();
    }

    int tempBedCount(Long wardId) {
        if (wardId == null) {
            return 0;
        }
        Long count = bedRepository.selectCount(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getWardId, wardId)
                .eq(BedEntity::getAddedBed, 1)
                .ne(BedEntity::getStatus, "DISABLED")
                .isNull(BedEntity::getArchivedAt));
        return count == null ? 0 : count.intValue();
    }

    int tempBedLimit() {
        int configured = bedProperties == null ? 2 : bedProperties.getWardTempBedLimit();
        return Math.max(configured, 0);
    }

    String patientGender(InpatientEncounterEntity encounter) {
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

    void requireDoctor(long doctorId, Long departmentId) {
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(
                Long.toString(doctorId),
                departmentId == null ? null : Long.toString(departmentId)
        );
        if (doctor == null || !"ACTIVE".equals(doctor.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用或不属于收治科室");
        }
    }

    void requireActiveCareLevel(long careLevelId) {
        CareLevelEntity level = careLevelMapper.selectById(careLevelId);
        if (level == null) {
            throw new DomainExceptions.ResourceNotFoundException("护理级别不存在");
        }
        if (!"ACTIVE".equals(level.getStatus())) {
            throw new DomainExceptions.StateConflictException("护理级别未启用");
        }
    }

    void requireActiveDepartment(long departmentId) {
        StaffPort.DepartmentBrief department = staffPort.getDepartment(Long.toString(departmentId));
        if (department == null || !department.enabled()) {
            throw new DomainExceptions.StateConflictException("目标科室未启用");
        }
    }

    void requireReissueAllowed(InpatientEncounterEntity encounter, String expectedStatus, Long version) {
        if (!"PRE_ADMISSION".equals(encounter.getStatus()) && !"IN_HOSPITAL".equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前状态不能重发住院号");
        }
        if (expectedStatus != null && !expectedStatus.equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("住院状态与预期不一致");
        }
        requireOptionalVersion(encounter.getVersion(), version);
    }

    BedEntity requireBed(long bedId) {
        BedEntity bed = bedRepository.selectById(bedId);
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        return bed;
    }

    InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity entity = encounterRepository.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return entity;
    }

    InpatientApplicationEntity requireApplication(Long id) {
        InpatientApplicationEntity entity = id == null ? null : applicationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        return entity;
    }

    Encounter reload(long id) {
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

    static void requireOptionalVersion(Integer current, Long expected) {
        if (expected == null) {
            return;
        }
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, expected)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
    }

    static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            throw new DomainExceptions.ValidationException("操作者编号不能为空");
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("操作者编号格式错误");
        }
    }

    static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
