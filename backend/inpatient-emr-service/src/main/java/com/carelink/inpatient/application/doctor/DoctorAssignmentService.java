package com.carelink.inpatient.application.doctor;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignment;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignmentRejectRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignmentRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorCandidate;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendation;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendationRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.VersionedActionRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

@Service
public class DoctorAssignmentService {

    private static final Logger log = LoggerFactory.getLogger(DoctorAssignmentService.class);
    static final String TYPE_DOCTOR = "DOCTOR_ASSIGNMENT";
    private static final Set<String> ROLES = Set.of("ATTENDING", "RESIDENT", "CONSULTANT");
    private static final Set<String> ACTIVE_PATIENT = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");

    private final InpatientEncounterMapper encounterMapper;
    private final DoctorAssignmentMapper assignmentMapper;
    private final AiRecommendationMapper recommendationMapper;
    private final StaffPort staffPort;
    private final AiPort aiPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public DoctorAssignmentService(
            InpatientEncounterMapper encounterMapper,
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
        this.encounterMapper = encounterMapper;
        this.assignmentMapper = assignmentMapper;
        this.recommendationMapper = recommendationMapper;
        this.staffPort = staffPort;
        this.aiPort = aiPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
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
            InpatientEncounterEntity encounter = requireEncounter(id);
            String departmentId = optional(safe.departmentId());
            if (departmentId == null) {
                departmentId = text(encounter.getAdmittingDepartmentId());
            }
            if (departmentId == null) {
                throw new DomainExceptions.ValidationException("科室编号不能为空");
            }
            DoctorScoreContext context = encounterContext(encounter, departmentId);
            List<DoctorCandidate> candidates = scoreDoctors(context, optional(safe.specialtyCode()), !Boolean.FALSE.equals(safe.includeWorkload()));
            Ranked ranked = rerankDoctors(context, candidates);
            String finalDepartment = departmentId;
            return write(() -> storeRecommendation(actor, encounter, safe, finalDepartment, ranked));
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
        return title != null && ("RESIDENT".equalsIgnoreCase(title.trim()) || title.contains("住院医师"));
    }

    /** 从已排序候选中筛本科室住院医师并重排 rank，顺序沿用专科/负荷评分。 */
    static List<DoctorCandidate> residentCandidates(List<DoctorCandidate> candidates) {
        List<DoctorCandidate> residents = new ArrayList<>();
        for (DoctorCandidate candidate : candidates == null ? List.<DoctorCandidate>of() : candidates) {
            if (isResidentTitle(candidate.title())) {
                residents.add(copyRank(candidate, residents.size() + 1));
            }
        }
        return List.copyOf(residents);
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
        DoctorScoreContext context = applicationContext(application, departmentId);
        List<DoctorCandidate> candidates = scoreDoctors(context, specialtyCode, !Boolean.FALSE.equals(includeWorkload));
        Ranked ranked = rerankDoctors(context, candidates);
        List<DoctorCandidate> residents = residentCandidates(ranked.candidates);
        return write(() -> {
            ApplicationRecommendation attending = storeApplicationRecommendation(
                    application, departmentId, specialtyCode, includeWorkload, ranked);
            DoctorRecommendation resident = residents.isEmpty() ? null : storeApplicationRecommendation(
                    application, departmentId, specialtyCode, includeWorkload,
                    new Ranked(residents, ranked.engine, ranked.modelName, ranked.promptVersion, ranked.confidence))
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
        DoctorScoreContext context = applicationContext(application, departmentId);
        for (DoctorCandidate candidate : residentCandidates(scoreDoctors(context, null, true))) {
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
        DoctorScoreContext context = encounterContext(encounter, departmentId.trim());
        List<DoctorCandidate> candidates = scoreDoctors(context, null, true);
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
            InpatientEncounterEntity encounter = requireEncounter(id);
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(text(doctorId), text(encounter.getAdmittingDepartmentId()));
            if (doctor == null || !"ACTIVE".equals(doctor.status())) {
                throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
            }
            if (recommendationId != null) {
                requireUsableRecommendation(recommendationId, id, TYPE_DOCTOR);
            }
            Long actorId = requireActorId(actor);
            // D-13 医生分配先 PENDING、主任确认后生效；主任本人分配视为已确认直接生效。
            boolean chief = actor.hasRole(RoleCode.CHIEF);
            String reason = optional(command.reason());
            if (reason != null && reason.length() > 500) {
                throw new DomainExceptions.ValidationException("分配原因不能超过 500 字");
            }
            return write(() -> assignInTransaction(
                    encounter.getId(), doctorId, role, recommendationId, command.workloadSnapshot(), actorId,
                    null, !chief, reason));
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
            DoctorAssignmentEntity assignment = requireAssignment(id);
            if (!"PENDING".equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以确认生效");
            }
            requireExactVersion(assignment.getVersion(), command.version());
            Long actorId = requireActorId(actor);
            return write(() -> confirmInTransaction(id, actorId, command.version()));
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
            DoctorAssignmentEntity assignment = requireAssignment(id);
            if (!"PENDING".equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以拒接");
            }
            requireExactVersion(assignment.getVersion(), command.version());
            if (!actor.hasRole(RoleCode.CHIEF)) {
                StaffPort.DoctorIdentity identity = requireActiveDoctor(actor.userId());
                if (!identity.doctorId().equals(text(assignment.getDoctorId()))) {
                    throw new DomainExceptions.AccessDeniedForResourceException("只有被分配的医生本人可以拒接");
                }
            }
            Long actorId = requireActorId(actor);
            return write(() -> rejectInTransaction(id, reason, actorId, command.version()));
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
            DoctorAssignmentEntity assignment = requireAssignment(id);
            if (!"ACTIVE".equals(assignment.getStatus())) {
                throw new DomainExceptions.StateConflictException("只有生效中的医生分配可以接诊确认");
            }
            if (assignment.getVersion() == null || assignment.getVersion().longValue() != command.version()) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("资源已被并发修改，请刷新后重试");
            }
            StaffPort.DoctorIdentity identity = requireActiveDoctor(actor.userId());
            if (!identity.doctorId().equals(text(assignment.getDoctorId()))) {
                throw new DomainExceptions.AccessDeniedForResourceException("只有被分配的医生本人可以接诊确认");
            }
            Long actorId = requireActorId(actor);
            return write(() -> acceptInTransaction(id, comment, actorId, command.version()));
        });
    }

    public List<DoctorAssignment> history(String encounterId) {
        ActorContext.requireStaff();
        long id = requiredId(encounterId, "住院记录编号");
        requireEncounter(id);
        List<DoctorAssignmentEntity> rows = assignmentMapper.selectList(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, id)
                .orderByDesc(DoctorAssignmentEntity::getAssignedAt)
                .orderByDesc(DoctorAssignmentEntity::getId));
        Map<String, String> names = doctorNames(rows);
        List<DoctorAssignment> views = new ArrayList<>();
        for (DoctorAssignmentEntity row : rows) {
            views.add(toAssignment(row, names.get(text(row.getDoctorId()))));
        }
        return views;
    }

    private record DoctorScoreContext(
            Long encounterId,
            Long applicationId,
            String departmentId,
            String diagnosisName,
            String diagnosisCode,
            String severity,
            String insuranceType,
            String admissionType
    ) {
    }

    private DoctorScoreContext encounterContext(InpatientEncounterEntity encounter, String departmentId) {
        return new DoctorScoreContext(
                encounter.getId(),
                null,
                departmentId,
                encounter.getAdmissionDiagnosisName(),
                encounter.getAdmissionDiagnosisCode(),
                encounter.getSeverity(),
                encounter.getInsuranceType(),
                encounter.getAdmissionType()
        );
    }

    private DoctorScoreContext applicationContext(InpatientApplicationEntity application, String departmentId) {
        return new DoctorScoreContext(
                null,
                application.getId(),
                departmentId,
                application.getPreliminaryDiagnosisName(),
                application.getPreliminaryDiagnosisCode(),
                application.getSeverity(),
                application.getInsuranceType(),
                applicationAdmissionType(application.getSourceType())
        );
    }

    private static String applicationAdmissionType(String sourceType) {
        if (sourceType == null) {
            return null;
        }
        return switch (sourceType.trim()) {
            case "OUTPATIENT" -> "ELECTIVE";
            case "EMERGENCY" -> "EMERGENCY";
            case "INTERNAL" -> "TRANSFER";
            default -> null;
        };
    }


    /** 职称码转中文展示，未知职称不暴露英文码。 */
    private static String titleLabel(String title) {
        return switch (title == null ? "" : title) {
            case "CHIEF" -> "主任医师";
            case "ATTENDING" -> "主治医师";
            case "RESIDENT" -> "住院医师";
            case "EXAM_DOCTOR" -> "检查医生";
            case "PHARMACIST" -> "药师";
            default -> "医生";
        };
    }

    private List<DoctorCandidate> scoreDoctors(DoctorScoreContext context, String specialtyCode, boolean includeWorkload) {
        StaffPort.PortPage<StaffPort.DoctorBrief> page = staffPort.searchDoctors(
                new StaffPort.DoctorSearchQuery(null, List.of(context.departmentId()), true, "DOCTOR", null, 1, 100));
        List<DraftDoctor> drafts = new ArrayList<>();
        for (StaffPort.DoctorBrief doctor : page.items()) {
            if (doctor == null || doctor.doctorId() == null || !"ACTIVE".equals(doctor.status())) {
                continue;
            }
            drafts.add(scoreOne(context, doctor, specialtyCode, includeWorkload));
        }
        drafts.sort(Comparator.comparingInt(DraftDoctor::score).reversed()
                .thenComparing(draft -> draft.doctor.doctorId(), Comparator.nullsLast(String::compareTo)));
        List<DoctorCandidate> candidates = new ArrayList<>();
        int rank = 1;
        for (DraftDoctor draft : drafts) {
            candidates.add(draft.toCandidate(rank++));
        }
        return List.copyOf(candidates);
    }

    private DraftDoctor scoreOne(DoctorScoreContext context, StaffPort.DoctorBrief doctor, String specialtyCode, boolean includeWorkload) {
        DraftDoctor draft = new DraftDoctor(doctor, context.departmentId());
        List<String> matches = specialtyMatches(doctor, specialtyCode);
        draft.matches.addAll(matches);
        if (!matches.isEmpty()) {
            draft.score += 40;
            draft.reasons.add("专科匹配");
        }
        int titleScore = switch (doctor.title() == null ? "" : doctor.title()) {
            case "CHIEF" -> 30;
            case "ATTENDING" -> 20;
            case "RESIDENT" -> 10;
            default -> 0;
        };
        if (titleScore > 0) {
            draft.score += titleScore;
            draft.reasons.add("职称" + titleLabel(doctor.title()));
        }
        // 患者情况适配：危重优先高职称；自费/低报销且病情平稳优先低职称控费
        String severity = context.severity() == null ? "" : context.severity();
        String insurance = context.insuranceType() == null ? "" : context.insuranceType();
        boolean critical = severity.contains("危") || severity.contains("重") || "CRITICAL".equalsIgnoreCase(severity) || "SEVERE".equalsIgnoreCase(severity);
        boolean selfPay = insurance.contains("自费") || "SELF_PAY".equalsIgnoreCase(insurance) || "SELF".equalsIgnoreCase(insurance);
        String title = doctor.title() == null ? "" : doctor.title();
        if (critical && ("CHIEF".equals(title) || "ATTENDING".equals(title))) {
            draft.score += 25;
            draft.reasons.add("病情危重优先高职称");
        }
        if (!critical && selfPay && ("RESIDENT".equals(title) || "ATTENDING".equals(title))) {
            draft.score += 15;
            draft.reasons.add("自费患者费用适配");
        }
        if (includeWorkload) {
            draft.activePatients = activePatientCount(doctor.doctorId());
            draft.score += Math.max(0, 50 - draft.activePatients * 5);
            draft.reasons.add("在管患者" + draft.activePatients);
        }
        if (draft.reasons.isEmpty()) {
            draft.reasons.add("科室在岗医生");
        }
        return draft;
    }

    private List<String> specialtyMatches(StaffPort.DoctorBrief doctor, String specialtyCode) {
        if (specialtyCode == null) {
            return List.of();
        }
        List<String> matches = new ArrayList<>();
        if (doctor.specialty() != null && doctor.specialty().contains(specialtyCode)) {
            matches.add(doctor.specialty());
        }
        if (doctor.specialtyTags() != null) {
            for (String tag : doctor.specialtyTags()) {
                if (tag != null && (tag.contains(specialtyCode) || specialtyCode.contains(tag))) {
                    matches.add(tag);
                }
            }
        }
        return matches;
    }

    private int activePatientCount(String doctorId) {
        Long id;
        try {
            id = Long.valueOf(doctorId);
        } catch (NumberFormatException ex) {
            return 0;
        }
        Long count = encounterMapper.selectCount(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .in(InpatientEncounterEntity::getStatus, ACTIVE_PATIENT)
                .and(query -> query.eq(InpatientEncounterEntity::getAttendingDoctorId, id)
                        .or()
                        .eq(InpatientEncounterEntity::getResidentDoctorId, id)));
        return count == null ? 0 : count.intValue();
    }

    private Ranked rerankDoctors(DoctorScoreContext context, List<DoctorCandidate> candidates) {
        if (candidates.isEmpty()) {
            return new Ranked(candidates, "RULE", null, null, new BigDecimal("0.550"));
        }
        try {
            ObjectNode input = objectMapper.createObjectNode();
            if (context.encounterId() != null) {
                input.put("encounterId", text(context.encounterId()));
            } else if (context.applicationId() != null) {
                input.put("applicationId", text(context.applicationId()));
            }
            input.put("recommendationType", TYPE_DOCTOR);
            // 患者画像：诊断、病情严重度、医保/经济情况、入院类型——匹配要综合考虑
            ObjectNode patient = input.putObject("patient");
            patient.put("diagnosisName", context.diagnosisName());
            patient.put("diagnosisCode", context.diagnosisCode());
            patient.put("severity", context.severity());
            patient.put("insuranceType", context.insuranceType());
            patient.put("admissionType", context.admissionType());
            var ids = input.putArray("candidateDoctorIds");
            var profiles = input.putArray("candidates");
            Set<String> allowed = new java.util.HashSet<>();
            for (DoctorCandidate candidate : candidates) {
                ids.add(candidate.doctorId());
                allowed.add(candidate.doctorId());
                ObjectNode profile = profiles.addObject();
                profile.put("doctorId", candidate.doctorId());
                profile.put("title", candidate.title());
                profile.put("activePatientCount", candidate.activePatientCount());
                profile.put("ruleScore", candidate.score());
                var matches = profile.putArray("specialtyMatch");
                candidate.specialtyMatch().forEach(matches::add);
            }
            String requestKey = context.encounterId() != null
                    ? "doctor-" + context.encounterId()
                    : "doctor-app-" + context.applicationId();
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    requestKey + "-" + clock.millis(),
                    AiPort.InpatientAiScene.INPATIENT_DOCTOR_RANK,
                    "1",
                    input
            ));
            LinkedHashSet<String> known = new LinkedHashSet<>();
            collectIds(response == null ? null : response.output(), "doctorId", known, allowed);
            if (known.isEmpty()) {
                return new Ranked(candidates, "RULE", null, null, new BigDecimal("0.550"));
            }
            Map<String, DoctorCandidate> byId = new HashMap<>();
            for (DoctorCandidate candidate : candidates) {
                byId.put(candidate.doctorId(), candidate);
            }
            List<DoctorCandidate> ordered = new ArrayList<>();
            for (String doctorId : known) {
                DoctorCandidate candidate = byId.remove(doctorId);
                if (candidate != null) {
                    ordered.add(candidate);
                }
            }
            ordered.addAll(byId.values());
            List<DoctorCandidate> reranked = new ArrayList<>();
            int rank = 1;
            for (DoctorCandidate candidate : ordered) {
                reranked.add(copyRank(candidate, rank++));
            }
            String model = response == null ? null : clip(response.modelVersion(), 64);
            String prompt = response == null ? null : clip(response.promptVersion(), 32);
            return new Ranked(List.copyOf(reranked), "HYBRID", model, prompt, new BigDecimal("0.800"));
        } catch (RuntimeException ex) {
            return new Ranked(candidates, "RULE", null, null, new BigDecimal("0.550"));
        }
    }

    private DoctorRecommendation storeRecommendation(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            DoctorRecommendationRequest request,
            String departmentId,
            Ranked ranked
    ) {
        LocalDateTime now = utcNow();
        Long actorId = actorId(actor);
        ObjectNode input = objectMapper.createObjectNode();
        input.put("departmentId", departmentId);
        if (request.specialtyCode() != null) {
            input.put("specialtyCode", request.specialtyCode());
        }
        input.put("includeWorkload", !Boolean.FALSE.equals(request.includeWorkload()));
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setEncounterId(encounter.getId());
        entity.setRecommendationType(TYPE_DOCTOR);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(json(input));
        entity.setCandidatesJson(json(ranked.candidates));
        entity.setRecommendedJson(ranked.candidates.isEmpty() ? "{}" : json(ranked.candidates.get(0)));
        entity.setExplanation("按科室、专科和在管负荷排序，未直接写入医生分配");
        entity.setExpiresAt(now.plusMinutes(30));
        entity.setConfidence(ranked.confidence);
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        return new DoctorRecommendation(
                text(shown.getId()),
                text(shown.getEncounterId()),
                ranked.candidates,
                utc(shown.getExpiresAt()),
                shown.getConfidence()
        );
    }

    private ApplicationRecommendation storeApplicationRecommendation(
            InpatientApplicationEntity application,
            String departmentId,
            String specialtyCode,
            Boolean includeWorkload,
            Ranked ranked
    ) {
        LocalDateTime now = utcNow();
        Long actorId = actorId(ActorContext.requireStaff());
        ObjectNode input = objectMapper.createObjectNode();
        input.put("applicationId", text(application.getId()));
        input.put("departmentId", departmentId);
        if (specialtyCode != null) {
            input.put("specialtyCode", specialtyCode);
        }
        input.put("includeWorkload", !Boolean.FALSE.equals(includeWorkload));
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setApplicationId(application.getId());
        entity.setEncounterId(null);
        entity.setRecommendationType(TYPE_DOCTOR);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(json(input));
        entity.setCandidatesJson(json(ranked.candidates));
        entity.setRecommendedJson(ranked.candidates.isEmpty() ? "{}" : json(ranked.candidates.get(0)));
        entity.setExplanation("申请级医生推荐：按科室、专科和在管负荷排序，未直接写入医生分配");
        entity.setExpiresAt(now.plusMinutes(30));
        entity.setConfidence(ranked.confidence);
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        DoctorRecommendation recommendation = new DoctorRecommendation(
                text(shown.getId()),
                null,
                ranked.candidates,
                utc(shown.getExpiresAt()),
                shown.getConfidence()
        );
        return new ApplicationRecommendation(recommendation, shown.getEngine());
    }

    /**
     * 入院接收事务内指派医生：校验医生 ACTIVE 且属于住院记录收治科室，写 doctor_assignment(ACTIVE,
     * source=AI_SUGGESTED/MANUAL, recommendation_id, workload_snapshot)，同步 encounter attending/resident，
     * 并把申请级医生推荐（encounter_id=null && application_id=id）标记 ACCEPTED。
     */
    public DoctorAssignment assignForApplication(
            long encounterId,
            long doctorId,
            String role,
            String doctorRecommendationId,
            long applicationId,
            Long actorId
    ) {
        Long recommendationId = optionalId(doctorRecommendationId, "医生推荐编号");
        return write(() -> {
            sqlSession.clearCache();
            InpatientEncounterEntity encounter = requireEncounter(encounterId);
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(text(doctorId), text(encounter.getAdmittingDepartmentId()));
            if (doctor == null || !"ACTIVE".equals(doctor.status())) {
                throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
            }
            if (recommendationId != null) {
                requireUsableApplicationRecommendation(recommendationId, applicationId, TYPE_DOCTOR);
            }
            return assignInTransaction(encounterId, doctorId, role, recommendationId, null, actorId, applicationId);
        });
    }

    /** 取消已接收 PRE_ADMISSION 申请时结束该 encounter 所有 ACTIVE 医生分配；与取消同一外层事务。 */
    public void endActiveAssignmentsForEncounter(long encounterId, Long actorId, LocalDateTime now) {
        write(() -> {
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
            return Boolean.TRUE;
        });
    }

    private DoctorAssignment assignInTransaction(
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

    private DoctorAssignment assignInTransaction(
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
        LocalDateTime now = utcNow();
        int bumped = encounterMapper.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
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
        int workload = workloadSnapshot != null ? workloadSnapshot : activePatientCount(Long.toString(doctorId));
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
            int rows = encounterMapper.update(null, update);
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
        return toAssignment(stored == null ? assignment : stored);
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

    private DoctorAssignment confirmInTransaction(long assignmentId, Long actorId, Long version) {
        sqlSession.clearCache();
        DoctorAssignmentEntity assignment = requireAssignment(assignmentId);
        if (!"PENDING".equals(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以确认生效");
        }
        requireExactVersion(assignment.getVersion(), version);
        LocalDateTime now = utcNow();
        InpatientEncounterEntity encounter = requireEncounter(assignment.getEncounterId());
        int bumped = encounterMapper.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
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
            if (encounterMapper.update(null, update) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录已被并发修改，请刷新后重试");
            }
        }
        sqlSession.clearCache();
        DoctorAssignmentEntity stored = assignmentMapper.selectById(assignmentId);
        return toAssignment(stored == null ? assignment : stored);
    }

    private DoctorAssignment rejectInTransaction(long assignmentId, String reason, Long actorId, Long version) {
        sqlSession.clearCache();
        DoctorAssignmentEntity assignment = requireAssignment(assignmentId);
        if (!"PENDING".equals(assignment.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有待主任确认的医生分配可以拒接");
        }
        requireExactVersion(assignment.getVersion(), version);
        assignment.setStatus("REJECTED");
        assignment.setRejectedBy(actorId);
        assignment.setRejectedAt(utcNow());
        assignment.setRejectReason(reason);
        assignment.setEndedAt(utcNow());
        assignment.setUpdatedBy(actorId);
        if (assignmentMapper.updateById(assignment) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("医生分配已被并发修改，请刷新后重试");
        }
        sqlSession.clearCache();
        DoctorAssignmentEntity stored = assignmentMapper.selectById(assignmentId);
        return toAssignment(stored == null ? assignment : stored);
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

    private DoctorAssignment acceptInTransaction(long assignmentId, String comment, Long actorId, Long version) {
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
        return toAssignment(stored == null ? assignment : stored);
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

    private AiRecommendationEntity requireUsableRecommendation(long id, long encounterId, String type) {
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
        if (entity.getExpiresAt() != null && !entity.getExpiresAt().isAfter(utcNow())) {
            throw new DomainExceptions.StateConflictException("推荐已过期");
        }
        return entity;
    }

    private StaffPort.DoctorIdentity requireActiveDoctor(String userId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(userId);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        return identity;
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private DoctorAssignmentEntity requireAssignment(long id) {
        sqlSession.clearCache();
        DoctorAssignmentEntity assignment = assignmentMapper.selectById(id);
        if (assignment == null) {
            throw new DomainExceptions.ResourceNotFoundException("医生分配不存在");
        }
        return assignment;
    }

    private DoctorAssignment toAssignment(DoctorAssignmentEntity entity) {
        return toAssignment(entity, doctorName(entity.getDoctorId()));
    }

    private DoctorAssignment toAssignment(DoctorAssignmentEntity entity, String name) {
        return new DoctorAssignment(
                text(entity.getId()),
                text(entity.getEncounterId()),
                text(entity.getDoctorId()),
                name,
                entity.getRole(),
                entity.getStatus(),
                entity.getSource(),
                text(entity.getAssignedBy()),
                utc(entity.getAssignedAt()),
                utc(entity.getEndedAt()),
                entity.getVersion() == null ? 0 : entity.getVersion(),
                entity.getReason(),
                text(entity.getConfirmedBy()),
                utc(entity.getConfirmedAt()),
                text(entity.getRejectedBy()),
                utc(entity.getRejectedAt()),
                entity.getRejectReason()
        );
    }

    private Map<String, String> doctorNames(List<DoctorAssignmentEntity> rows) {
        List<String> ids = new ArrayList<>();
        for (DoctorAssignmentEntity row : rows) {
            String id = text(row.getDoctorId());
            if (id != null && !ids.contains(id)) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new HashMap<>();
        try {
            for (int offset = 0; offset < ids.size(); offset += 100) {
                List<String> chunk = ids.subList(offset, Math.min(offset + 100, ids.size()));
                StaffPort.PortPage<StaffPort.DoctorBrief> page = staffPort.searchDoctors(
                        new StaffPort.DoctorSearchQuery(List.copyOf(chunk), null, null, 1, chunk.size()));
                if (page == null || page.items() == null) {
                    continue;
                }
                for (StaffPort.DoctorBrief doctor : page.items()) {
                    if (doctor != null && doctor.doctorId() != null) {
                        names.put(doctor.doctorId(), doctor.doctorName());
                    }
                }
            }
        } catch (DomainExceptions.ExternalServiceException ex) {
            log.warn("医生姓名批量查询失败，历史列表保留空姓名: {}", ex.getMessage());
            return Map.of();
        }
        return names;
    }

    private String doctorName(Long doctorId) {
        if (doctorId == null) {
            return null;
        }
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(text(doctorId), null);
            return doctor == null ? null : doctor.doctorName();
        } catch (DomainExceptions.ResourceNotFoundException | DomainExceptions.AccessDeniedForResourceException ex) {
            return null;
        }
    }

    private void collectIds(JsonNode node, String fieldName, Set<String> into, Set<String> allowed) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                if (fieldName.equals(entry.getKey()) && entry.getValue().isValueNode()) {
                    String id = entry.getValue().asText();
                    if (allowed.contains(id)) {
                        into.add(id);
                    }
                } else {
                    collectIds(entry.getValue(), fieldName, into, allowed);
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectIds(child, fieldName, into, allowed));
        }
    }

    private static DoctorCandidate copyRank(DoctorCandidate candidate, int rank) {
        return new DoctorCandidate(
                rank,
                candidate.doctorId(),
                candidate.doctorName(),
                candidate.departmentId(),
                candidate.title(),
                candidate.specialtyMatch(),
                candidate.activePatientCount(),
                candidate.score(),
                candidate.reasons()
        );
    }

    private String json(Object value) {
        JsonNode node = value instanceof JsonNode jsonNode
                ? jsonNode
                : value == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(value);
        String raw = ConfigJson.write(objectMapper, node);
        return raw == null || raw.isBlank() ? "{}" : raw;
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

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String text(Long id) {
        return id == null ? null : Long.toString(id);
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

    private static void requireVersion(Long version) {
        if (version == null || version < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
    }

    private static void requireExactVersion(Integer current, Long requested) {
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, requested)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("资源已被并发修改，请刷新后重试");
        }
    }

    private static String limit(String value, int max, String label) {
        String text = optional(value);
        if (text != null && text.length() > max) {
            throw new DomainExceptions.ValidationException(label + "不能超过 " + max + " 字");
        }
        return text;
    }

    private static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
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

    private record Ranked(
            List<DoctorCandidate> candidates,
            String engine,
            String modelName,
            String promptVersion,
            BigDecimal confidence
    ) {
    }

    private static final class DraftDoctor {
        private final StaffPort.DoctorBrief doctor;
        private final String departmentId;
        private int score;
        private int activePatients;
        private final List<String> matches = new ArrayList<>();
        private final List<String> reasons = new ArrayList<>();

        private DraftDoctor(StaffPort.DoctorBrief doctor, String departmentId) {
            this.doctor = doctor;
            this.departmentId = departmentId;
        }

        private int score() {
            return score;
        }

        private DoctorCandidate toCandidate(int rank) {
            return new DoctorCandidate(
                    rank,
                    doctor.doctorId(),
                    doctor.doctorName(),
                    departmentId,
                    doctor.title(),
                    List.copyOf(matches),
                    reasons.stream().anyMatch(reason -> reason.startsWith("在管患者")) ? activePatients : null,
                    score,
                    List.copyOf(reasons)
            );
        }
    }
}
