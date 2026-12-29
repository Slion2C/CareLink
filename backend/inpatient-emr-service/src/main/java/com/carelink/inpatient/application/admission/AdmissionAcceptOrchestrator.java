package com.carelink.inpatient.application.admission;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.admission.AdmissionModels.AcceptApplicationCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.AdmissionAcceptResult;
import com.carelink.inpatient.application.bed.BedAllocationService;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.doctor.DoctorAssignmentService;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignment;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Service
public class AdmissionAcceptOrchestrator {

    final InpatientApplicationMapper applicationMapper;
    final InpatientEncounterRepository encounterRepository;
    final WardRepository wardRepository;
    final BedRepository bedRepository;
    final BedAllocationService bedAllocationService;
    final DoctorAssignmentService doctorAssignmentService;
    final IdempotencyGuard idempotencyGuard;
    final ObjectMapper objectMapper;
    final SqlSession sqlSession;
    final Clock clock;
    final TransactionTemplate transactionTemplate;
    private final AtomicInteger sequences = new AtomicInteger();
    private final String nodeToken;
    private com.carelink.inpatient.application.common.AuditRecorder auditRecorder =
            com.carelink.inpatient.application.common.AuditRecorder.noop();

    public AdmissionAcceptOrchestrator(
            InpatientApplicationMapper applicationMapper,
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
            BedRepository bedRepository,
            BedAllocationService bedAllocationService,
            DoctorAssignmentService doctorAssignmentService,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.applicationMapper = applicationMapper;
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
        this.bedRepository = bedRepository;
        this.bedAllocationService = bedAllocationService;
        this.doctorAssignmentService = doctorAssignmentService;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }

    public void setAuditRecorder(com.carelink.inpatient.application.common.AuditRecorder auditRecorder) {
        this.auditRecorder = auditRecorder;
    }

    public AdmissionAcceptResult accept(String applicationId, String idempotencyKey, AcceptApplicationCommand command) {
        long id = AdmissionRules.requiredId(applicationId, "申请单编号");
        AcceptApplicationCommand safe = command == null ? new AcceptApplicationCommand(null, null, null) : command;
        // 新安置路径（预留床位/指派医生/推荐）允许 HEAD_NURSE 或 CHIEF（超限加床仅 CHIEF 可由 reserve 校验放行）；
        // 旧路径严格保持只允许 HEAD_NURSE。
        boolean placementPath = Boolean.TRUE.equals(safe.reserveBed())
                || AdmissionRules.blankToNull(safe.attendingDoctorId()) != null
                || AdmissionRules.blankToNull(safe.bedRecommendationId()) != null
                || AdmissionRules.blankToNull(safe.doctorRecommendationId()) != null
                || AdmissionRules.blankToNull(safe.residentDoctorId()) != null
                || AdmissionRules.blankToNull(safe.residentDoctorRecommendationId()) != null;
        AuthenticatedActor actor = placementPath
                ? ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF)
                : ActorContext.requireRole(RoleCode.HEAD_NURSE);
        Long wardId = AdmissionRules.optionalId(safe.targetWardId(), "病区编号");
        Long bedId = AdmissionRules.optionalId(safe.preferredBedId(), "床位编号");
        Long attendingDoctorId = AdmissionRules.optionalId(safe.attendingDoctorId(), "医生编号");
        Long bedRecommendationId = AdmissionRules.optionalId(safe.bedRecommendationId(), "床位推荐编号");
        Long doctorRecommendationId = AdmissionRules.optionalId(safe.doctorRecommendationId(), "医生推荐编号");
        Long residentDoctorId = AdmissionRules.optionalId(safe.residentDoctorId(), "住院医师编号");
        Long residentDoctorRecommendationId = AdmissionRules.optionalId(
                safe.residentDoctorRecommendationId(), "住院医师推荐编号");
        boolean reserveBed = Boolean.TRUE.equals(safe.reserveBed());
        if (reserveBed) {
            if (bedId == null) {
                throw new DomainExceptions.ValidationException("预留床位必须同时指定有效床位（preferredBedId）");
            }
        }
        if (bedRecommendationId != null && (!reserveBed || bedId == null)) {
            throw new DomainExceptions.ValidationException("床位推荐编号必须与 reserveBed=true 及有效床位同时提供");
        }
        if (doctorRecommendationId != null && attendingDoctorId == null) {
            throw new DomainExceptions.ValidationException("医生推荐编号必须与 attendingDoctorId 同时提供");
        }
        if (residentDoctorRecommendationId != null && residentDoctorId == null) {
            throw new DomainExceptions.ValidationException("住院医师推荐编号必须与 residentDoctorId 同时提供");
        }
        if (residentDoctorId != null && residentDoctorId.equals(attendingDoctorId)) {
            throw new DomainExceptions.ValidationException("住院医师不能与主治医生为同一人");
        }
        return idempotencyGuard.execute(actor.userId(), "A-05:" + id, idempotencyKey, canonical(safe), () -> {
            if (!placementPath) {
                // 旧路径：行为完全不变（preferredBedId 仅用于校验/取病区，不锁床）
                InpatientApplicationEntity entity = requireApplication(id);
                requireStatus(entity, "SUBMITTED", "只有已提交的申请可以接收");
                requireNoActiveEncounter(entity.getPatientId(), null);
                assertNurseTargetWardScope(actor,
                        requirePlacement(entity.getTargetDepartmentId(), wardId, bedId),
                        entity.getTargetDepartmentId());
                AdmissionAcceptResult result = write(() -> acceptInTransaction(actor, entity, wardId, bedId));
                auditRecorder.record("ADMISSION_ACCEPT", "ENCOUNTER", result.encounterId());
                return result;
            }
            // 事务外预查（事务内 Feign 清零）：性别事实、主治/住院医师资格与默认住院医师
            // 均在外层事务前完成，事务内只用预查结果复核本地状态。
            InpatientApplicationEntity snapshot = requireApplication(id);
            Long targetDepartmentId = snapshot.getTargetDepartmentId();
            com.carelink.inpatient.application.bed.BedAllocationService.GenderFacts genderFacts =
                    reserveBed && bedAllocationService != null
                            ? bedAllocationService.precheckGenderForApplication(snapshot) : null;
            StaffPort.DoctorBrief attendingBrief = attendingDoctorId != null && doctorAssignmentService != null
                    ? doctorAssignmentService.requireActiveDoctorInDepartment(attendingDoctorId, targetDepartmentId)
                    : null;
            Long resolvedResidentDoctorId = residentDoctorId != null ? residentDoctorId
                    : doctorAssignmentService == null ? null
                            : doctorAssignmentService.defaultResidentDoctorId(snapshot, attendingDoctorId);
            StaffPort.DoctorBrief residentBrief = resolvedResidentDoctorId != null && doctorAssignmentService != null
                    ? doctorAssignmentService.requireActiveDoctorInDepartment(resolvedResidentDoctorId, targetDepartmentId)
                    : null;
            PlacementPrecheck precheck = new PlacementPrecheck(
                    targetDepartmentId, genderFacts, attendingBrief, resolvedResidentDoctorId, residentBrief);
            AdmissionAcceptResult result = write(() -> acceptWithPlacementInTransaction(
                    actor, id, wardId, bedId, attendingDoctorId, bedRecommendationId, doctorRecommendationId,
                    reserveBed, residentDoctorRecommendationId, precheck));
            auditRecorder.record("ADMISSION_ACCEPT", "ENCOUNTER", result.encounterId());
            return result;
        });
    }

    private record PlacementPrecheck(
            Long targetDepartmentId,
            com.carelink.inpatient.application.bed.BedAllocationService.GenderFacts genderFacts,
            StaffPort.DoctorBrief attendingBrief,
            Long resolvedResidentDoctorId,
            StaffPort.DoctorBrief residentBrief
    ) {
    }

    private AdmissionAcceptResult acceptWithPlacementInTransaction(
            AuthenticatedActor actor,
            long applicationId,
            Long wardId,
            Long bedId,
            Long attendingDoctorId,
            Long bedRecommendationId,
            Long doctorRecommendationId,
            boolean reserveBed,
            Long residentDoctorRecommendationId,
            PlacementPrecheck precheck
    ) {
        if (bedAllocationService == null || doctorAssignmentService == null) {
            throw new IllegalStateException("住院安置编排服务未配置");
        }
        sqlSession.clearCache();
        InpatientApplicationEntity application = applicationMapper.selectOne(
                new LambdaQueryWrapper<InpatientApplicationEntity>()
                        .eq(InpatientApplicationEntity::getId, applicationId)
                        .last("FOR UPDATE"));
        if (application == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        requireStatus(application, "SUBMITTED", "只有已提交的申请可以接收");
        if (!Objects.equals(application.getTargetDepartmentId(), precheck.targetDepartmentId())) {
            throw new DomainExceptions.StateConflictException("拟收治科室已变化，请刷新后重试");
        }
        requireNoActiveEncounter(application.getPatientId(), null);
        Long live = encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getApplicationId, application.getId())
                .ne(InpatientEncounterEntity::getStatus, "CANCELLED"));
        if (live != null && live > 0) {
            throw new DomainExceptions.StateConflictException("该申请已生成住院记录");
        }
        Long resolvedWardId = null;
        if (bedId != null || wardId != null) {
            resolvedWardId = requirePlacement(application.getTargetDepartmentId(), wardId, bedId);
            assertNurseTargetWardScope(actor, resolvedWardId, application.getTargetDepartmentId());
        }
        LocalDateTime now = AdmissionRules.utcNow(clock);
        Long actorId = AdmissionRules.actorId(actor);
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setVersion(0);
        encounter.setApplicationId(application.getId());
        encounter.setPatientId(application.getPatientId());
        encounter.setSourceVisitId(application.getSourceVisitId());
        encounter.setAdmittingDepartmentId(application.getTargetDepartmentId());
        encounter.setWardId(resolvedWardId);
        encounter.setCareLevelId(application.getExpectedCareLevelId());
        encounter.setAdmissionType(AdmissionRules.admissionType(application.getSourceType()));
        encounter.setAdmissionDiagnosisCode(application.getPreliminaryDiagnosisCode());
        encounter.setAdmissionDiagnosisName(application.getPreliminaryDiagnosisName());
        encounter.setStatus("PRE_ADMISSION");
        encounter.setInsuranceType(application.getInsuranceType());
        encounter.setSeverity(application.getSeverity() == null ? "STABLE" : application.getSeverity());
        encounter.setSourceRegistrationId(application.getSourceRegistrationId());
        encounter.setCreatedBy(actorId);
        encounter.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(
                () -> {
                    encounter.setId(null);
                    encounter.setInpatientNo(AdmissionRules.inpatientNo(
                            clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> encounterRepository.insert(encounter),
                encounter::getInpatientNo,
                "住院号已存在",
                "该申请已生成住院记录"
        );

        String finalWardId = AdmissionRules.text(resolvedWardId);
        String finalRoomId = null;
        String finalBedId = null;
        String bedAssignmentId = null;
        String doctorAssignmentId = null;
        if (reserveBed && bedId != null) {
            BedAssignment reservation = bedAllocationService.reserveForApplication(
                    encounter.getId(),
                    bedId,
                    AdmissionRules.text(bedRecommendationId),
                    application.getId(),
                    "入院接收预留床位",
                    precheck.genderFacts());
            finalWardId = firstNonBlank(reservation.wardId(), finalWardId);
            finalRoomId = reservation.roomId();
            finalBedId = reservation.bedId();
            bedAssignmentId = reservation.assignmentId();
        }
        if (attendingDoctorId != null) {
            DoctorAssignment assignment = doctorAssignmentService.assignForApplication(
                    encounter.getId(),
                    attendingDoctorId,
                    "ATTENDING",
                    AdmissionRules.text(doctorRecommendationId),
                    application.getId(),
                    actorId,
                    precheck.attendingBrief(),
                    precheck.targetDepartmentId());
            doctorAssignmentId = assignment.assignmentId();
        }
        // 分床/指派主治的同时指派住院医师：前端已选则用所选，未选默认本科室住院医师首选，
        // 使新患者进入住院医师管辖（病历盒子/助手可见），无本科室住院医师时不跨科凑人。
        Long resolvedResidentDoctorId = precheck.resolvedResidentDoctorId();
        String residentAssignmentId = null;
        if (resolvedResidentDoctorId != null) {
            DoctorAssignment residentAssignment = doctorAssignmentService.assignForApplication(
                    encounter.getId(),
                    resolvedResidentDoctorId,
                    "RESIDENT",
                    AdmissionRules.text(residentDoctorRecommendationId),
                    application.getId(),
                    actorId,
                    precheck.residentBrief(),
                    precheck.targetDepartmentId());
            residentAssignmentId = residentAssignment.assignmentId();
        }
        // D-11 状态机 SUBMITTED → ACCEPTED → WAIT_BED → ADMITTED：已预留床位为 ACCEPTED
        //（待正式入院），未预留床位落 WAIT_BED（待床位），正式入院时写 ADMITTED。
        String applicationStatus = bedAssignmentId != null ? "ACCEPTED" : "WAIT_BED";
        application.setStatus(applicationStatus);
        application.setCurrentEncounterId(encounter.getId());
        application.setAcceptedAt(now);
        application.setAcceptedBy(actorId);
        application.setUpdatedBy(actorId);
        touch(application);
        return new AdmissionAcceptResult(
                AdmissionRules.text(application.getId()),
                application.getApplyNo(),
                applicationStatus,
                encounter.getInpatientNo(),
                AdmissionRules.text(encounter.getId()),
                "PRE_ADMISSION",
                finalWardId,
                finalRoomId,
                finalBedId,
                bedAssignmentId,
                AdmissionRules.text(attendingDoctorId),
                doctorAssignmentId,
                AdmissionRules.text(resolvedResidentDoctorId),
                residentAssignmentId
        );
    }

    private AdmissionAcceptResult acceptInTransaction(
            AuthenticatedActor actor,
            InpatientApplicationEntity application,
            Long wardId,
            Long bedId
    ) {
        sqlSession.clearCache();
        requireNoActiveEncounter(application.getPatientId(), null);
        Long live = encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getApplicationId, application.getId())
                .ne(InpatientEncounterEntity::getStatus, "CANCELLED"));
        if (live != null && live > 0) {
            throw new DomainExceptions.StateConflictException("该申请已生成住院记录");
        }
        Long resolvedWardId = requirePlacement(application.getTargetDepartmentId(), wardId, bedId);
        assertNurseTargetWardScope(actor, resolvedWardId, application.getTargetDepartmentId());
        LocalDateTime now = AdmissionRules.utcNow(clock);
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setVersion(0);
        encounter.setApplicationId(application.getId());
        encounter.setPatientId(application.getPatientId());
        encounter.setSourceVisitId(application.getSourceVisitId());
        encounter.setAdmittingDepartmentId(application.getTargetDepartmentId());
        encounter.setWardId(resolvedWardId);
        encounter.setCareLevelId(application.getExpectedCareLevelId());
        encounter.setAdmissionType(AdmissionRules.admissionType(application.getSourceType()));
        encounter.setAdmissionDiagnosisCode(application.getPreliminaryDiagnosisCode());
        encounter.setAdmissionDiagnosisName(application.getPreliminaryDiagnosisName());
        encounter.setStatus("PRE_ADMISSION");
        encounter.setInsuranceType(application.getInsuranceType());
        encounter.setSeverity(application.getSeverity() == null ? "STABLE" : application.getSeverity());
        encounter.setSourceRegistrationId(application.getSourceRegistrationId());
        Long actorId = AdmissionRules.actorId(actor);
        encounter.setCreatedBy(actorId);
        encounter.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(
                () -> {
                    encounter.setId(null);
                    encounter.setInpatientNo(AdmissionRules.inpatientNo(
                            clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> encounterRepository.insert(encounter),
                encounter::getInpatientNo,
                "住院号已存在",
                "该申请已生成住院记录"
        );
        // D-11 状态机 SUBMITTED → ACCEPTED → WAIT_BED → ADMITTED：已预留床位为 ACCEPTED
        //（待正式入院），未预留床位落 WAIT_BED（待床位），正式入院时写 ADMITTED。
        String applicationStatus = "WAIT_BED"; // 旧路径不锁床，接收后待床位
        application.setStatus(applicationStatus);
        application.setCurrentEncounterId(encounter.getId());
        application.setAcceptedAt(now);
        application.setAcceptedBy(actorId);
        application.setUpdatedBy(actorId);
        touch(application);
        return new AdmissionAcceptResult(
                AdmissionRules.text(application.getId()),
                application.getApplyNo(),
                applicationStatus,
                encounter.getInpatientNo(),
                AdmissionRules.text(encounter.getId()),
                "PRE_ADMISSION"
        );
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private void assertNurseTargetWardScope(
            AuthenticatedActor actor, Long resolvedWardId, Long targetDepartmentId) {
        String wardCode = null;
        Long wardDepartmentId = targetDepartmentId;
        boolean localActiveWard = false;
        if (resolvedWardId != null) {
            WardEntity ward = wardRepository.selectById(resolvedWardId);
            if (ward != null) {
                wardCode = ward.getWardCode();
                wardDepartmentId = ward.getDepartmentId();
                localActiveWard = "ACTIVE".equals(ward.getStatus());
            }
        } else if (wardRepository != null) {
            // 未指定病区/床位接收：本地存在 ACTIVE 病区时护士长可接收（待分床），
            // 无本地病区仍拒绝，不放大到全院。
            Long active = wardRepository.selectCount(new LambdaQueryWrapper<WardEntity>()
                    .eq(WardEntity::getStatus, "ACTIVE"));
            localActiveWard = active != null && active > 0;
        }
        ClinicalAccess.assertNurseWardScope(actor, resolvedWardId, wardCode, wardDepartmentId,
                localActiveWard);
    }

    private Long requirePlacement(Long targetDepartmentId, Long wardId, Long bedId) {
        if (wardId != null) {
            WardEntity ward = wardRepository.selectById(wardId);
            if (ward == null) {
                throw new DomainExceptions.ResourceNotFoundException("病区不存在");
            }
            if (!"ACTIVE".equals(ward.getStatus())) {
                throw new DomainExceptions.StateConflictException("病区未启用");
            }
            if (!Objects.equals(ward.getDepartmentId(), targetDepartmentId)) {
                throw new DomainExceptions.StateConflictException("病区不属于拟收治科室");
            }
        }
        if (bedId == null) {
            return wardId;
        }
        BedEntity bed = bedRepository.selectById(bedId);
        if (bed == null) {
            throw new DomainExceptions.ResourceNotFoundException("床位不存在");
        }
        WardEntity bedWard = bed.getWardId() == null ? null : wardRepository.selectById(bed.getWardId());
        if (bedWard == null || !"ACTIVE".equals(bedWard.getStatus())
                || !Objects.equals(bedWard.getDepartmentId(), targetDepartmentId)) {
            throw new DomainExceptions.StateConflictException("床位所属病区不可用");
        }
        if (wardId != null && !Objects.equals(bed.getWardId(), wardId)) {
            throw new DomainExceptions.StateConflictException("床位不属于指定病区");
        }
        if (!"AVAILABLE".equals(bed.getStatus())) {
            throw new DomainExceptions.StateConflictException("床位不可用");
        }
        return wardId != null ? wardId : bed.getWardId();
    }

    Boolean cancelInTransaction(
            AuthenticatedActor actor,
            InpatientApplicationEntity entity,
            String reason
    ) {
        entity.setStatus("CANCELLED");
        entity.setCancelledAt(AdmissionRules.utcNow(clock));
        entity.setCancelReason(reason);
        entity.setUpdatedBy(AdmissionRules.actorId(actor));
        touch(entity);
        if (entity.getCurrentEncounterId() != null) {
            sqlSession.clearCache();
            InpatientEncounterEntity encounter = encounterRepository.selectById(entity.getCurrentEncounterId());
            if (encounter == null) {
                throw new DomainExceptions.ResourceNotFoundException("关联住院记录不存在");
            }
            if (!Objects.equals(encounter.getApplicationId(), entity.getId())) {
                throw new DomainExceptions.StateConflictException("住院记录不属于该申请");
            }
            if (!"PRE_ADMISSION".equals(encounter.getStatus())) {
                throw new DomainExceptions.StateConflictException("住院记录已不是预住院，不能取消");
            }
            Long actorId = AdmissionRules.actorId(actor);
            // 取消已接收申请时同步释放预留床位并结束 ACTIVE 医生分配，避免床位/医生关系泄漏（同一事务）。
            if (bedAllocationService != null) {
                bedAllocationService.releaseForCancelledEncounter(encounter.getId(), actorId, "取消入院申请释放预留床位");
            }
            if (doctorAssignmentService != null) {
                doctorAssignmentService.endActiveAssignmentsForEncounter(
                        encounter.getId(), actorId, AdmissionRules.utcNow(clock));
            }
            sqlSession.clearCache();
            InpatientEncounterEntity current = encounterRepository.selectById(encounter.getId());
            if (current == null) {
                throw new DomainExceptions.ResourceNotFoundException("关联住院记录不存在");
            }
            if (!"PRE_ADMISSION".equals(current.getStatus())) {
                throw new DomainExceptions.StateConflictException("住院记录已不是预住院，不能取消");
            }
            current.setStatus("CANCELLED");
            current.setCloseReason(AdmissionRules.clip(reason, 255));
            current.setUpdatedBy(actorId);
            PersistenceFailures.update(() -> encounterRepository.updateById(current), "住院记录更新冲突");
        }
        return Boolean.TRUE;
    }

    private InpatientApplicationEntity requireApplication(long id) {
        sqlSession.clearCache();
        InpatientApplicationEntity entity = applicationMapper.selectById(id);
        if (entity == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院申请不存在");
        }
        return entity;
    }

    private void requireStatus(InpatientApplicationEntity entity, String expected, String message) {
        if (!expected.equals(entity.getStatus())) {
            throw new DomainExceptions.StateConflictException(message);
        }
    }

    private void requireNoActiveEncounter(Long patientId, Long excludeEncounterId) {
        ActiveEncounterGuard.requireNoActiveEncounter(
                encounterRepository, wardRepository, bedRepository, patientId, excludeEncounterId);
    }

    private void touch(InpatientApplicationEntity entity) {
        PersistenceFailures.update(() -> applicationMapper.updateById(entity), "住院申请更新冲突");
    }

    private <T> T write(Supplier<T> action) {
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
}
