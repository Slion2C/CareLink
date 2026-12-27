package com.carelink.inpatient.application.doctor;

import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignment;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignmentRejectRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignmentRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorCandidate;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendation;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendationRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.VersionedActionRequest;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.carelink.inpatient.application.doctor.DoctorAssignmentTexts.*;

/**
 * 医生分配门面：推荐/指派/确认/拒接/接诊/历史的对外入口与幂等、写事务编排。
 * 评分与推荐落库见 DoctorScoringService，事务内状态迁移见
 * DoctorAssignmentWriter，医生目录与视图转换见 DoctorDirectorySupport。
 */
@Service
public class DoctorAssignmentService {

    static final String TYPE_DOCTOR = DoctorAssignmentTexts.TYPE_DOCTOR;
    private static final Set<String> ROLES = Set.of("ATTENDING", "RESIDENT", "CONSULTANT");
    static final Set<String> ACTIVE_PATIENT = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");

    private final DoctorScoringService scoring;
    private final DoctorAssignmentWriter writer;
    private final DoctorDirectorySupport directory;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    /** 历史列表数据范围断言解析病区编码用；可选注入，缺失时按数字病区/科室/责任人判。 */
    @Autowired(required = false)
    private WardRepository wardRepository;

    @Autowired
    public DoctorAssignmentService(DoctorScoringService scoring,
                                   DoctorAssignmentWriter writer,
                                   DoctorDirectorySupport directory,
                                   IdempotencyGuard idempotencyGuard,
                                   ObjectMapper objectMapper,
                                   PlatformTransactionManager transactionManager) {
        this.scoring = scoring;
        this.writer = writer;
        this.directory = directory;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 兼容既有单测的旧构造器：按原依赖组装协作者。 */
    public DoctorAssignmentService(
            InpatientEncounterRepository encounterRepository,
            DoctorAssignmentMapper assignmentMapper,
            AiRecommendationMapper recommendationMapper,
            StaffPort staffPort,
            AiPort aiPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this(assemble(encounterRepository, assignmentMapper, recommendationMapper, staffPort, aiPort,
                idempotencyGuard, objectMapper, sqlSession, clock, transactionManager));
    }

    private DoctorAssignmentService(Components components) {
        this(components.scoring, components.writer, components.directory,
                components.idempotencyGuard, components.objectMapper, components.transactionManager);
    }

    private record Components(DoctorScoringService scoring, DoctorAssignmentWriter writer,
                              DoctorDirectorySupport directory, IdempotencyGuard idempotencyGuard,
                              ObjectMapper objectMapper, PlatformTransactionManager transactionManager) {
    }

    private static Components assemble(InpatientEncounterRepository encounterRepository,
                                       DoctorAssignmentMapper assignmentMapper,
                                       AiRecommendationMapper recommendationMapper,
                                       StaffPort staffPort,
                                       AiPort aiPort,
                                       IdempotencyGuard idempotencyGuard,
                                       ObjectMapper objectMapper,
                                       SqlSession sqlSession,
                                       Clock clock,
                                       PlatformTransactionManager transactionManager) {
        DoctorScoringService scoring = new DoctorScoringService(
                encounterRepository, recommendationMapper, staffPort, aiPort, objectMapper, sqlSession, clock);
        return new Components(scoring,
                new DoctorAssignmentWriter(encounterRepository, assignmentMapper, recommendationMapper,
                        sqlSession, clock, scoring),
                new DoctorDirectorySupport(staffPort),
                idempotencyGuard, objectMapper, transactionManager);
    }

    public DoctorRecommendation recommend(String encounterId, String idempotencyKey, DoctorRecommendationRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.NURSE, RoleCode.HEAD_NURSE);
        long id = requiredId(encounterId, "住院记录编号");
        DoctorRecommendationRequest safe = command == null
                ? new DoctorRecommendationRequest(null, null, null)
                : command;
        optionalId(safe.departmentId(), "科室编号");
        limit(safe.specialtyCode(), 64, "专科编码");
        return idempotencyGuard.execute(actor.userId(), "C-08:" + id, idempotencyKey, canonical(safe), () -> {
            InpatientEncounterEntity encounter = writer.requireEncounter(id);
            String departmentId = optional(safe.departmentId());
            if (departmentId == null) {
                departmentId = text(encounter.getAdmittingDepartmentId());
            }
            if (departmentId == null) {
                throw new DomainExceptions.ValidationException("科室编号不能为空");
            }
            DoctorScoringService.DoctorScoreContext context = scoring.encounterContext(encounter, departmentId);
            List<DoctorCandidate> candidates = scoring.scoreDoctors(context, optional(safe.specialtyCode()), !Boolean.FALSE.equals(safe.includeWorkload()));
            DoctorScoringService.Ranked ranked = scoring.rerankDoctors(context, candidates);
            String finalDepartment = departmentId;
            return write(() -> scoring.storeRecommendation(actor, encounter, safe, finalDepartment, ranked));
        });
    }

    /** 申请级医生推荐结果：主治候选 + 本科室住院医师候选（独立推荐快照，避免同一推荐被采纳两次）。 */
    public record ApplicationRecommendation(
            DoctorRecommendation recommendation,
            String engine,
            DoctorRecommendation residentRecommendation
    ) {
        public ApplicationRecommendation(DoctorRecommendation recommendation, String engine) {
            this(recommendation, engine, null);
        }
    }

    /** 住院医师职称识别：兼容职称码与中文职称，未知职称不冒充住院医师。 */
    static boolean isResidentTitle(String title) {
        return DoctorScoringService.isResidentTitle(title);
    }

    /** 从已排序候选中筛本科室住院医师并重排 rank，顺序沿用专科/负荷评分。 */
    static List<DoctorCandidate> residentCandidates(List<DoctorCandidate> candidates) {
        return DoctorScoringService.residentCandidates(candidates);
    }

    /**
     * 申请级医生推荐：不依赖 encounter，使用申请诊断/病情/医保/来源类型/拟收治科室评分，
     * 写 ai_recommendation(application_id, encounter_id=null, type=DOCTOR_ASSIGNMENT, status=GENERATED)，
     * 不写 doctor_assignment；AI 重排失败自动回退 RULE。
     */
    public ApplicationRecommendation recommendForApplication(
            InpatientApplicationEntity application,
            String specialtyCodeRaw,
            Boolean includeWorkload
    ) {
        if (application == null || application.getId() == null) {
            throw new DomainExceptions.ValidationException("住院申请不能为空");
        }
        String departmentId = text(application.getTargetDepartmentId());
        if (departmentId == null) {
            throw new DomainExceptions.ValidationException("科室编号不能为空");
        }
        String specialtyCode = limit(specialtyCodeRaw, 64, "专科编码");
        DoctorScoringService.DoctorScoreContext context = scoring.applicationContext(application, departmentId);
        List<DoctorCandidate> candidates = scoring.scoreDoctors(context, specialtyCode, !Boolean.FALSE.equals(includeWorkload));
        DoctorScoringService.Ranked ranked = scoring.rerankDoctors(context, candidates);
        List<DoctorCandidate> residents = residentCandidates(ranked.candidates());
        return write(() -> {
            ApplicationRecommendation attending = scoring.storeApplicationRecommendation(
                    application, departmentId, specialtyCode, includeWorkload, ranked);
            DoctorRecommendation resident = residents.isEmpty() ? null : scoring.storeApplicationRecommendation(
                    application, departmentId, specialtyCode, includeWorkload,
                    new DoctorScoringService.Ranked(residents, ranked.engine(), ranked.modelName(), ranked.promptVersion(), ranked.confidence()))
                    .recommendation();
            return new ApplicationRecommendation(attending.recommendation(), attending.engine(), resident);
        });
    }

    /**
     * 接收分床未显式选住院医师时的默认人选：拟收治科室住院医师中评分最高者（排除已选主治本人）。
     * 无本科室住院医师时返回 null，不跨科室凑人。
     */
    public Long defaultResidentDoctorId(InpatientApplicationEntity application, Long excludeDoctorId) {
        if (application == null || application.getTargetDepartmentId() == null) {
            return null;
        }
        String departmentId = text(application.getTargetDepartmentId());
        DoctorScoringService.DoctorScoreContext context = scoring.applicationContext(application, departmentId);
        for (DoctorCandidate candidate : residentCandidates(scoring.scoreDoctors(context, null, true))) {
            Long doctorId = optionalId(candidate.doctorId(), "医生编号");
            if (doctorId != null && !doctorId.equals(excludeDoctorId)) {
                return doctorId;
            }
        }
        return null;
    }

    /**
     * 目标科室医生候选（Phase 2 调配推荐复用）：只评分排序返回 topN，不写 ai_recommendation、不落 doctor_assignment。
     */
    public List<DoctorCandidate> candidatesForDepartment(
            InpatientEncounterEntity encounter,
            String departmentId,
            int limit
    ) {
        if (encounter == null || departmentId == null || departmentId.isBlank() || limit < 1) {
            return List.of();
        }
        DoctorScoringService.DoctorScoreContext context = scoring.encounterContext(encounter, departmentId.trim());
        List<DoctorCandidate> candidates = scoring.scoreDoctors(context, null, true);
        return candidates.size() <= limit ? candidates : List.copyOf(candidates.subList(0, limit));
    }

    public DoctorAssignment assign(String encounterId, String idempotencyKey, DoctorAssignmentRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.HEAD_NURSE, RoleCode.CHIEF, RoleCode.ATTENDING);
        long id = requiredId(encounterId, "住院记录编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long doctorId = requiredId(command.doctorId(), "医生编号");
        String role = oneOf(command.role(), ROLES, "医生角色");
        Long recommendationId = optionalId(command.recommendationId(), "推荐编号");
        if (command.workloadSnapshot() != null && command.workloadSnapshot() < 0) {
            throw new DomainExceptions.ValidationException("在管患者数不能为负");
        }
        return idempotencyGuard.execute(actor.userId(), "C-09:" + id, idempotencyKey, canonical(command), () -> {
            InpatientEncounterEntity encounter = writer.requireEncounter(id);
            directory.requireActiveDoctorInDepartment(doctorId, encounter.getAdmittingDepartmentId());
            if (recommendationId != null) {
                writer.requireUsableRecommendation(recommendationId, id, TYPE_DOCTOR);
            }
            Long actorId = requireActorId(actor);
            // D-13 医生分配先 PENDING、主任确认后生效；主任本人分配视为已确认直接生效。
            boolean chief = actor.hasRole(RoleCode.CHIEF);
            String reason = optional(command.reason());
            if (reason != null && reason.length() > 500) {
                throw new DomainExceptions.ValidationException("分配原因不能超过 500 字");
            }
            DoctorAssignmentEntity stored = write(() -> writer.assignInTransaction(
                    encounter.getId(), doctorId, role, recommendationId, command.workloadSnapshot(), actorId,
                    null, !chief, reason));
            return directory.toAssignment(stored);
        });
    }

    /** D-13 主任确认：PENDING → ACTIVE，结束同角色原 ACTIVE 并同步住院记录责任医生。 */
    public DoctorAssignment confirm(String assignmentId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.CHIEF);
        long id = requiredId(assignmentId, "医生分配编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "C-10C:" + id, idempotencyKey, canonical(command), () -> {
            DoctorAssignmentEntity assignment = writer.requireAssignment(id);
            if (!"PENDING".equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以确认生效");
            }
            requireExactVersion(assignment.getVersion(), command.version());
            Long actorId = requireActorId(actor);
            return directory.toAssignment(write(() -> writer.confirmInTransaction(id, actorId, command.version())));
        });
    }

    /** D-13 拒接：被分配医生本人（或主任）拒接待确认分配，原因必填并留痕；重新分配另起一行。 */
    public DoctorAssignment reject(String assignmentId, String idempotencyKey, DoctorAssignmentRejectRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        long id = requiredId(assignmentId, "医生分配编号");
        if (command == null || command.reason() == null || command.reason().isBlank()) {
            throw new DomainExceptions.ValidationException("拒接必须填写原因");
        }
        String reason = command.reason().trim();
        if (reason.length() > 500) {
            throw new DomainExceptions.ValidationException("拒接原因不能超过 500 字");
        }
        requireVersion(command.version());
        return idempotencyGuard.execute(actor.userId(), "C-10R:" + id, idempotencyKey, canonical(command), () -> {
            DoctorAssignmentEntity assignment = writer.requireAssignment(id);
            if (!"PENDING".equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以拒接");
            }
            requireExactVersion(assignment.getVersion(), command.version());
            if (!actor.hasRole(RoleCode.CHIEF)) {
                StaffPort.DoctorIdentity identity = directory.requireActiveDoctor(actor.userId());
                if (!identity.doctorId().equals(text(assignment.getDoctorId()))) {
                    throw new DomainExceptions.AccessDeniedForResourceException("只有被分配的医生本人可以拒接");
                }
            }
            Long actorId = requireActorId(actor);
            return directory.toAssignment(write(() -> writer.rejectInTransaction(id, reason, actorId, command.version())));
        });
    }

    public DoctorAssignment accept(String assignmentId, String idempotencyKey, VersionedActionRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        long id = requiredId(assignmentId, "医生分配编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
        requireVersion(command.version());
        String comment = optional(command.comment());
        if (comment != null && comment.length() > 500) {
            throw new DomainExceptions.ValidationException("备注不能超过 500 字");
        }
        return idempotencyGuard.execute(actor.userId(), "C-10:" + id, idempotencyKey, canonical(command), () -> {
            DoctorAssignmentEntity assignment = writer.requireAssignment(id);
            if (!"ACTIVE".equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有生效中的医生分配可以接诊确认");
            }
            if (assignment.getVersion() == null || assignment.getVersion().longValue() != command.version()) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("资源已被并发修改，请刷新后重试");
            }
            StaffPort.DoctorIdentity identity = directory.requireActiveDoctor(actor.userId());
            if (!identity.doctorId().equals(text(assignment.getDoctorId()))) {
                throw new DomainExceptions.AccessDeniedForResourceException("只有被分配的医生本人可以接诊确认");
            }
            Long actorId = requireActorId(actor);
            return directory.toAssignment(write(() -> writer.acceptInTransaction(id, comment, actorId, command.version())));
        });
    }

    public List<DoctorAssignment> history(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        long id = requiredId(encounterId, "住院记录编号");
        InpatientEncounterEntity encounter = writer.requireEncounter(id);
        // 数据范围断言：病区/科室/责任人（ADMIN/QC 放行），与住院/医嘱读口径一致。
        String wardCode = null;
        if (encounter.getWardId() != null && wardRepository != null
                && !actor.canAccessWard(Long.toString(encounter.getWardId()))) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        directory.assertHistoryAccess(actor, encounter, wardCode);
        List<DoctorAssignmentEntity> rows = writer.historyRows(id);
        Map<String, String> names = directory.doctorNames(rows);
        List<DoctorAssignment> views = new ArrayList<>();
        for (DoctorAssignmentEntity row : rows) {
            views.add(directory.toAssignment(row, names.get(text(row.getDoctorId()))));
        }
        return views;
    }

    /**
     * 入院接收事务内指派医生：校验医生 ACTIVE 且属于住院记录收治科室，写 doctor_assignment(ACTIVE,
     * source=AI_SUGGESTED/MANUAL, recommendation_id, workload_snapshot)，同步 encounter attending/resident，
     * 并把申请级医生推荐（encounter_id=null && application_id=id）标记 ACCEPTED。
     */
    /** 事务外预查：医生 ACTIVE 且属于目标科室（与指派内校验同口径），返回简报供事务内复核与查名。 */
    public StaffPort.DoctorBrief requireActiveDoctorInDepartment(long doctorId, Long departmentId) {
        return directory.requireActiveDoctorInDepartment(doctorId, departmentId);
    }

    /**
     * 独立调用入口：先事务外预查医生再进写事务。已被外层事务包裹的调用方
     * （入院接收）须改用带预查简报的重载并在外层事务前预查，避免事务内远程调用。
     */
    public DoctorAssignment assignForApplication(
            long encounterId,
            long doctorId,
            String role,
            String doctorRecommendationId,
            long applicationId,
            Long actorId
    ) {
        InpatientEncounterEntity encounter = writer.requireEncounter(encounterId);
        StaffPort.DoctorBrief doctor = requireActiveDoctorInDepartment(doctorId, encounter.getAdmittingDepartmentId());
        return assignForApplication(encounterId, doctorId, role, doctorRecommendationId, applicationId, actorId,
                doctor, encounter.getAdmittingDepartmentId());
    }

    public DoctorAssignment assignForApplication(
            long encounterId,
            long doctorId,
            String role,
            String doctorRecommendationId,
            long applicationId,
            Long actorId,
            StaffPort.DoctorBrief precheckedDoctor,
            Long departmentId
    ) {
        Long recommendationId = optionalId(doctorRecommendationId, "医生推荐编号");
        DoctorAssignmentEntity stored = write(() -> {
            writer.clearCache();
            InpatientEncounterEntity encounter = writer.requireEncounter(encounterId);
            if (!Objects.equals(encounter.getAdmittingDepartmentId(), departmentId)) {
                throw new DomainExceptions.StateConflictException("住院科室已变化，请刷新后重试");
            }
            if (recommendationId != null) {
                writer.requireUsableApplicationRecommendation(recommendationId, applicationId, TYPE_DOCTOR);
            }
            return writer.assignInTransaction(encounterId, doctorId, role, recommendationId, null, actorId, applicationId);
        });
        return directory.toAssignment(stored, precheckedDoctor == null ? null : precheckedDoctor.doctorName());
    }

    /** 取消已接收 PRE_ADMISSION 申请时结束该 encounter 所有 ACTIVE 医生分配；与取消同一外层事务。 */
    public void endActiveAssignmentsForEncounter(long encounterId, Long actorId, LocalDateTime now) {
        write(() -> {
            writer.endActiveAssignmentsForEncounter(encounterId, actorId, now);
            return Boolean.TRUE;
        });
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
