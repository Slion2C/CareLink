package com.carelink.inpatient.application.doctor;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.common.UtcTimes;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import static com.carelink.inpatient.application.doctor.DoctorAssignmentTexts.*;

/**
 * 医生分配写路径（事务内执行，调用方负责开写事务）：指派/确认/拒接/接诊的
 * 状态迁移、责任医生同步与推荐采纳标记，乐观锁冲突统一 409。
 */
@Service
class DoctorAssignmentWriter {

    private final InpatientEncounterRepository encounterRepository;
    private final DoctorAssignmentMapper assignmentMapper;
    private final AiRecommendationMapper recommendationMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final DoctorScoringService scoring;

    DoctorAssignmentWriter(InpatientEncounterRepository encounterRepository,
                           DoctorAssignmentMapper assignmentMapper,
                           AiRecommendationMapper recommendationMapper,
                           SqlSession sqlSession,
                           Clock clock,
                           DoctorScoringService scoring) {
        this.encounterRepository = encounterRepository;
        this.assignmentMapper = assignmentMapper;
        this.recommendationMapper = recommendationMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.scoring = scoring;
    }

    void clearCache() {
        sqlSession.clearCache();
    }

    List<DoctorAssignmentEntity> historyRows(long encounterId) {
        return assignmentMapper.selectList(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, encounterId)
                .orderByDesc(DoctorAssignmentEntity::getAssignedAt)
                .orderByDesc(DoctorAssignmentEntity::getId));
    }

    /** 取消已接收 PRE_ADMISSION 申请时结束该 encounter 所有 ACTIVE 医生分配；与取消同一外层事务。 */
    void endActiveAssignmentsForEncounter(long encounterId, Long actorId, LocalDateTime now) {
        sqlSession.clearCache();
        List<DoctorAssignmentEntity> active = assignmentMapper.selectList(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, encounterId)
                .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        for (DoctorAssignmentEntity assignment : active) {
            assignment.setStatus("ENDED");
            assignment.setEndedAt(now);
            assignment.setUpdatedBy(actorId);
            int rows = assignmentMapper.updateById(assignment);
            if (rows != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
            }
        }
    }

    DoctorAssignmentEntity assignInTransaction(
            long encounterId,
            long doctorId,
            String role,
            Long recommendationId,
            Integer workloadSnapshot,
            Long actorId,
            Long applicationId
    ) {
        // 入院接收初始指派直接生效（患者入院即需责任医生）；后续调整分配走 PENDING 主任确认。
        return assignInTransaction(encounterId, doctorId, role, recommendationId, workloadSnapshot, actorId,
                applicationId, false, null);
    }

    DoctorAssignmentEntity assignInTransaction(
            long encounterId,
            long doctorId,
            String role,
            Long recommendationId,
            Integer workloadSnapshot,
            Long actorId,
            Long applicationId,
            boolean pending,
            String reason
    ) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        boolean duplicate = assignmentMapper.selectList(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                        .eq(DoctorAssignmentEntity::getEncounterId, encounterId)
                        .eq(DoctorAssignmentEntity::getDoctorId, doctorId)
                        .eq(DoctorAssignmentEntity::getRole, role)
                        .in(DoctorAssignmentEntity::getStatus, "ACTIVE", "PENDING"))
                .stream().anyMatch(row -> pending ? "PENDING".equals(row.getStatus()) : "ACTIVE".equals(row.getStatus()));
        if (duplicate) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("该医生已是当前" + role + "，无需重复分配");
        }
        LocalDateTime now = UtcTimes.now(clock);
        int bumped = encounterRepository.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1));
        if (bumped != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
        sqlSession.clearCache();
        encounter = requireEncounter(encounterId);
        // D-13 新分配取代同角色旧待确认行（SUPERSEDED 留痕）；PENDING 不结束现任 ACTIVE，
        // 主任确认生效时才结束现任并同步责任医生，避免确认前患者无人负责。
        for (DoctorAssignmentEntity stale : assignmentMapper.selectList(
                new LambdaQueryWrapper<DoctorAssignmentEntity>()
                        .eq(DoctorAssignmentEntity::getEncounterId, encounterId)
                        .eq(DoctorAssignmentEntity::getRole, role)
                        .eq(DoctorAssignmentEntity::getStatus, "PENDING"))) {
            stale.setStatus("SUPERSEDED");
            stale.setEndedAt(now);
            stale.setUpdatedBy(actorId);
            if (assignmentMapper.updateById(stale) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
            }
        }
        if (!pending) {
            endActiveAssignments(encounterId, role, actorId, now);
        }
        int workload = workloadSnapshot != null ? workloadSnapshot
                : scoring.activePatientCounts(List.of(doctorId)).getOrDefault(doctorId, 0);
        DoctorAssignmentEntity assignment = new DoctorAssignmentEntity();
        assignment.setVersion(0);
        assignment.setEncounterId(encounterId);
        assignment.setDoctorId(doctorId);
        assignment.setRole(role);
        assignment.setStatus(pending ? "PENDING" : "ACTIVE");
        assignment.setReason(reason);
        if (!pending && applicationId == null) {
            assignment.setConfirmedBy(actorId);
            assignment.setConfirmedAt(now);
        }
        assignment.setSource(recommendationId == null ? "MANUAL" : "AI_SUGGESTED");
        assignment.setRecommendationId(recommendationId);
        assignment.setWorkloadSnapshot(workload);
        assignment.setAssignedBy(actorId);
        assignment.setAssignedAt(now);
        assignment.setCreatedBy(actorId);
        assignment.setUpdatedBy(actorId);
        assignmentMapper.insert(assignment);
        if (!pending && ("ATTENDING".equals(role) || "RESIDENT".equals(role))) {
            LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                    .eq(InpatientEncounterEntity::getId, encounter.getId())
                    .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                    .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                    .set(InpatientEncounterEntity::getUpdatedAt, now)
                    .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
            if ("ATTENDING".equals(role)) {
                update.set(InpatientEncounterEntity::getAttendingDoctorId, doctorId);
            } else {
                update.set(InpatientEncounterEntity::getResidentDoctorId, doctorId);
            }
            int rows = encounterRepository.update(null, update);
            if (rows != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
            }
        }
        if (recommendationId != null) {
            if (applicationId != null) {
                acceptApplicationRecommendation(recommendationId, applicationId, assignment.getId(), actorId, now);
            } else {
                acceptRecommendation(recommendationId, encounterId, assignment.getId(), actorId, now);
            }
        }
        sqlSession.clearCache();
        DoctorAssignmentEntity stored = assignmentMapper.selectById(assignment.getId());
        return stored == null ? assignment : stored;
    }

    private void endActiveAssignments(long encounterId, String role, Long actorId, LocalDateTime now) {
        List<DoctorAssignmentEntity> current = assignmentMapper.selectList(
                new LambdaQueryWrapper<DoctorAssignmentEntity>()
                        .eq(DoctorAssignmentEntity::getEncounterId, encounterId)
                        .eq(DoctorAssignmentEntity::getRole, role)
                        .eq(DoctorAssignmentEntity::getStatus, "ACTIVE"));
        for (DoctorAssignmentEntity previous : current) {
            previous.setStatus("ENDED");
            previous.setEndedAt(now);
            previous.setUpdatedBy(actorId);
            if (assignmentMapper.updateById(previous) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
            }
        }
    }

    DoctorAssignmentEntity confirmInTransaction(long assignmentId, Long actorId, Long version) {
        sqlSession.clearCache();
        DoctorAssignmentEntity assignment = requireAssignment(assignmentId);
        if (!"PENDING".equals(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以确认生效");
        }
        requireExactVersion(assignment.getVersion(), version);
        LocalDateTime now = UtcTimes.now(clock);
        InpatientEncounterEntity encounter = requireEncounter(assignment.getEncounterId());
        int bumped = encounterRepository.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounter.getId())
                .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                .set(InpatientEncounterEntity::getUpdatedAt, now)
                .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1));
        if (bumped != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
        }
        sqlSession.clearCache();
        encounter = requireEncounter(assignment.getEncounterId());
        endActiveAssignments(assignment.getEncounterId(), assignment.getRole(), actorId, now);
        sqlSession.clearCache();
        assignment = requireAssignment(assignmentId);
        assignment.setStatus("ACTIVE");
        assignment.setConfirmedBy(actorId);
        assignment.setConfirmedAt(now);
        assignment.setUpdatedBy(actorId);
        if (assignmentMapper.updateById(assignment) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
        }
        if ("ATTENDING".equals(assignment.getRole()) || "RESIDENT".equals(assignment.getRole())) {
            LambdaUpdateWrapper<InpatientEncounterEntity> update = new LambdaUpdateWrapper<InpatientEncounterEntity>()
                    .eq(InpatientEncounterEntity::getId, encounter.getId())
                    .eq(InpatientEncounterEntity::getVersion, encounter.getVersion())
                    .set(InpatientEncounterEntity::getUpdatedBy, actorId)
                    .set(InpatientEncounterEntity::getUpdatedAt, now)
                    .set(InpatientEncounterEntity::getVersion, encounter.getVersion() + 1);
            if ("ATTENDING".equals(assignment.getRole())) {
                update.set(InpatientEncounterEntity::getAttendingDoctorId, assignment.getDoctorId());
            } else {
                update.set(InpatientEncounterEntity::getResidentDoctorId, assignment.getDoctorId());
            }
            if (encounterRepository.update(null, update) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
            }
        }
        sqlSession.clearCache();
        DoctorAssignmentEntity stored = assignmentMapper.selectById(assignmentId);
        return stored == null ? assignment : stored;
    }

    DoctorAssignmentEntity rejectInTransaction(long assignmentId, String reason, Long actorId, Long version) {
        sqlSession.clearCache();
        DoctorAssignmentEntity assignment = requireAssignment(assignmentId);
        if (!"PENDING".equals(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以拒接");
        }
        requireExactVersion(assignment.getVersion(), version);
        assignment.setStatus("REJECTED");
        assignment.setRejectedBy(actorId);
        assignment.setRejectedAt(UtcTimes.now(clock));
        assignment.setRejectReason(reason);
        assignment.setEndedAt(UtcTimes.now(clock));
        assignment.setUpdatedBy(actorId);
        if (assignmentMapper.updateById(assignment) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
        }
        sqlSession.clearCache();
        DoctorAssignmentEntity stored = assignmentMapper.selectById(assignmentId);
        return stored == null ? assignment : stored;
    }

    private void acceptApplicationRecommendation(
            Long recommendationId,
            long applicationId,
            long resultId,
            Long actorId,
            LocalDateTime now
    ) {
        sqlSession.clearCache();
        AiRecommendationEntity recommendation = requireUsableApplicationRecommendation(
                recommendationId, applicationId, TYPE_DOCTOR);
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

    AiRecommendationEntity requireUsableApplicationRecommendation(long id, long applicationId, String type) {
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
        if (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(UtcTimes.now(clock))) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }

    DoctorAssignmentEntity acceptInTransaction(long assignmentId, String comment, Long actorId, Long version) {
        sqlSession.clearCache();
        DoctorAssignmentEntity assignment = requireAssignment(assignmentId);
        if (!"ACTIVE".equals(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有生效中的医生分配可以接诊确认");
        }
        requireExactVersion(assignment.getVersion(), version);
        if (assignment.getReason() == null && comment != null) {
            assignment.setReason(comment);
        }
        assignment.setUpdatedBy(actorId);
        int rows = assignmentMapper.updateById(assignment);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
        }
        sqlSession.clearCache();
        DoctorAssignmentEntity stored = assignmentMapper.selectById(assignmentId);
        return stored == null ? assignment : stored;
    }

    private void acceptRecommendation(long recommendationId, long encounterId, long resultId, Long actorId, LocalDateTime now) {
        AiRecommendationEntity recommendation = requireUsableRecommendation(recommendationId, encounterId, TYPE_DOCTOR);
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

    AiRecommendationEntity requireUsableRecommendation(long id, long encounterId, String type) {
        sqlSession.clearCache();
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
        if (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(UtcTimes.now(clock))) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }


    InpatientEncounterEntity requireEncounter(long id) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    DoctorAssignmentEntity requireAssignment(long id) {
        sqlSession.clearCache();
        DoctorAssignmentEntity assignment = assignmentMapper.selectById(id);
        if (assignment == null) {
            throw new DomainExceptions.ResourceNotFoundException("医生分配不存在");
        }
        return assignment;
    }
}
