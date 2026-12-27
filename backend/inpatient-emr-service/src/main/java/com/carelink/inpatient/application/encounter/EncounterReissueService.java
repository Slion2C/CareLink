package com.carelink.inpatient.application.encounter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.EncounterBlockingReferenceRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Service
public class EncounterReissueService {

    private static final Set<String> HELD = Set.of("RESERVED", "ACTIVE");

    private final EncounterPlacementGuard guard;
    private final EncounterBlockingReferenceRepository blockingReferenceRepository;
    private final TransactionTemplate transactionTemplate;
    private final AtomicInteger sequences = new AtomicInteger();
    private final String nodeToken;

    public EncounterReissueService(
            EncounterPlacementGuard guard,
            EncounterBlockingReferenceRepository blockingReferenceRepository,
            PlatformTransactionManager transactionManager
    ) {
        this.guard = guard;
        this.blockingReferenceRepository = blockingReferenceRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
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
        Long actorId = EncounterPlacementGuard.actorId(actor);
        return guard.idempotencyGuard.execute(actor.userId(), "B-REISSUE:" + id, idempotencyKey, canonical(command), () -> {
            InpatientEncounterEntity encounter = guard.requireEncounter(id);
            guard.requireReissueAllowed(encounter, expected, command.version());
            if (blockingReferenceRepository.countBlockingReferences(id) > 0) {
                throw new DomainExceptions.StateConflictException("已有医嘱、执行、费用或病历，不能重发住院号");
            }
            ReissuePlan plan = new ReissuePlan(id, actorId, reason, expected, command.version());
            long createdId = write(() -> reissueInTransaction(plan));
            return guard.reload(createdId);
        });
    }

    private long reissueInTransaction(ReissuePlan plan) {
        guard.sqlSession.clearCache();
        InpatientEncounterEntity encounter = guard.requireEncounter(plan.encounterId);
        guard.requireReissueAllowed(encounter, plan.expectedStatus, plan.version);
        if (blockingReferenceRepository.countBlockingReferences(plan.encounterId) > 0) {
            throw new DomainExceptions.StateConflictException("已有医嘱、执行、费用或病历，不能重发住院号");
        }
        Long others = guard.encounterRepository.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getApplicationId, encounter.getApplicationId())
                .ne(InpatientEncounterEntity::getStatus, "CANCELLED")
                .ne(InpatientEncounterEntity::getId, encounter.getId()));
        if (others != null && others > 0) {
            throw new DomainExceptions.StateConflictException("该申请已有其他有效住院记录");
        }
        InpatientApplicationEntity application = guard.requireApplication(encounter.getApplicationId());
        // V17 在院唯一键：先取消原记录释放 active_patient_id，再插入新记录，
        // 否则同患者两条未出院记录撞唯一键。预分配新 ID 写 replaced_by，
        // 全程同事务，任一步失败回滚恢复原记录。
        long newEncounterId = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        cancelOriginal(encounter, newEncounterId, plan.reason, plan.actorId);
        InpatientEncounterEntity created = copyEncounter(encounter, plan.actorId, newEncounterId);
        pointApplication(application, created.getId(), plan.actorId);
        migrateReferences(encounter.getId(), created.getId(), plan.actorId);
        return created.getId();
    }

    private InpatientEncounterEntity copyEncounter(InpatientEncounterEntity source, Long actorId, long newEncounterId) {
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
                    created.setId(newEncounterId);
                    created.setInpatientNo(AdmissionRules.inpatientNo(
                            guard.clock.instant(), nodeToken, sequences.incrementAndGet()));
                },
                () -> guard.encounterRepository.insert(created),
                created::getInpatientNo,
                "住院号已存在",
                "住院记录写入冲突"
        );
        return created;
    }

    private void cancelOriginal(InpatientEncounterEntity encounter, long newId, String reason, Long actorId) {
        LocalDateTime now = AdmissionRules.utcNow(guard.clock);
        int rows = guard.encounterRepository.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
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
        LocalDateTime now = AdmissionRules.utcNow(guard.clock);
        int rows = guard.applicationMapper.update(null, new LambdaUpdateWrapper<InpatientApplicationEntity>()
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
        LocalDateTime now = AdmissionRules.utcNow(guard.clock);
        List<BedEntity> beds = guard.bedRepository.selectList(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getCurrentEncounterId, oldId));
        for (BedEntity bed : beds) {
            int rows = guard.bedRepository.update(null, new LambdaUpdateWrapper<BedEntity>()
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
        List<BedAssignmentEntity> assignments = guard.assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, oldId)
                .in(BedAssignmentEntity::getStatus, HELD));
        for (BedAssignmentEntity row : assignments) {
            row.setEncounterId(newId);
            row.setUpdatedBy(actorId);
            if (guard.assignmentMapper.updateById(row) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("床位分配已被并发修改，请刷新后重试");
            }
        }
        List<DoctorAssignmentEntity> doctors = guard.doctorMapper.selectList(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, oldId)
                .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        for (DoctorAssignmentEntity row : doctors) {
            row.setEncounterId(newId);
            row.setUpdatedBy(actorId);
            if (guard.doctorMapper.updateById(row) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
            }
        }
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

    private record ReissuePlan(
            long encounterId,
            Long actorId,
            String reason,
            String expectedStatus,
            Long version
    ) {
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
            return guard.objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }
}
