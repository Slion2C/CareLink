package com.carelink.inpatient.application.doctor;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.common.UtcTimes;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorCandidate;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendation;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendationRequest;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import static com.carelink.inpatient.application.doctor.DoctorAssignmentTexts.*;

/**
 * 医生推荐评分：科室候选评分（专科/职称/病情/医保/在管负荷）、AI 重排
 * （失败回退 RULE）与推荐快照落库；不写 doctor_assignment。
 */
@Service
class DoctorScoringService {

    private final InpatientEncounterRepository encounterRepository;
    private final AiRecommendationMapper recommendationMapper;
    private final StaffPort staffPort;
    private final AiPort aiPort;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;

    DoctorScoringService(InpatientEncounterRepository encounterRepository,
                         AiRecommendationMapper recommendationMapper,
                         StaffPort staffPort,
                         AiPort aiPort,
                         ObjectMapper objectMapper,
                         SqlSession sqlSession,
                         Clock clock) {
        this.encounterRepository = encounterRepository;
        this.recommendationMapper = recommendationMapper;
        this.staffPort = staffPort;
        this.aiPort = aiPort;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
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

    record DoctorScoreContext(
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

    DoctorScoreContext encounterContext(InpatientEncounterEntity encounter, String departmentId) {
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

    DoctorScoreContext applicationContext(InpatientApplicationEntity application, String departmentId) {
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

    List<DoctorCandidate> scoreDoctors(DoctorScoreContext context, String specialtyCode, boolean includeWorkload) {
        StaffPort.PortPage<StaffPort.DoctorBrief> page = staffPort.searchDoctors(
                new StaffPort.DoctorSearchQuery(null, List.of(context.departmentId()), true, "DOCTOR", null, 1, 100));
        List<StaffPort.DoctorBrief> doctors = page.items().stream()
                .filter(doctor -> doctor != null && doctor.doctorId() != null
                        && "ACTIVE".equals(doctor.status()))
                .toList();
        // 负荷批量统计：一次查询全部候选医生的在管患者，避免逐医生 count 的 N+1。
        Map<Long, Integer> workload = includeWorkload
                ? activePatientCounts(doctors.stream()
                        .map(doctor -> parseDoctorId(doctor.doctorId()))
                        .filter(java.util.Objects::nonNull)
                        .toList())
                : Map.of();
        List<DraftDoctor> drafts = new ArrayList<>();
        for (StaffPort.DoctorBrief doctor : doctors) {
            drafts.add(scoreOne(context, doctor, specialtyCode, includeWorkload, workload));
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

    private DraftDoctor scoreOne(
            DoctorScoreContext context, StaffPort.DoctorBrief doctor, String specialtyCode,
            boolean includeWorkload, Map<Long, Integer> workload) {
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
            draft.activePatients = workload.getOrDefault(parseDoctorId(doctor.doctorId()), 0);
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

    private static Long parseDoctorId(String doctorId) {
        try {
            return doctorId == null ? null : Long.valueOf(doctorId.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 批量统计候选医生在管患者数：一次查询 attending/resident 命中任一候选的在院记录，
     * 内存 tally；同一住院记录主治与住院医师为同一人时只计一次（与原逐医生
     * attending OR resident count 口径一致），两人不同则各计一次。
     */
    Map<Long, Integer> activePatientCounts(List<Long> requestedDoctorIds) {
        List<Long> doctorIds = requestedDoctorIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, Integer> counts = new HashMap<>();
        if (doctorIds.isEmpty()) {
            return counts;
        }
        List<InpatientEncounterEntity> encounters = encounterRepository.selectList(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .select(InpatientEncounterEntity::getAttendingDoctorId,
                                InpatientEncounterEntity::getResidentDoctorId)
                        .in(InpatientEncounterEntity::getStatus, DoctorAssignmentService.ACTIVE_PATIENT)
                        .and(query -> query.in(InpatientEncounterEntity::getAttendingDoctorId, doctorIds)
                                .or()
                                .in(InpatientEncounterEntity::getResidentDoctorId, doctorIds)));
        java.util.Set<Long> candidates = new java.util.HashSet<>(doctorIds);
        if (encounters != null) {
            for (InpatientEncounterEntity encounter : encounters) {
                Long attending = encounter.getAttendingDoctorId();
                Long resident = encounter.getResidentDoctorId();
                if (attending != null && candidates.contains(attending)) {
                    counts.merge(attending, 1, Integer::sum);
                }
                if (resident != null && !resident.equals(attending) && candidates.contains(resident)) {
                    counts.merge(resident, 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    Ranked rerankDoctors(DoctorScoreContext context, List<DoctorCandidate> candidates) {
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

    DoctorRecommendation storeRecommendation(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            DoctorRecommendationRequest request,
            String departmentId,
            Ranked ranked
    ) {
        LocalDateTime now = UtcTimes.now(clock);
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
        entity.setEngine(ranked.engine());
        entity.setModelName(ranked.modelName());
        entity.setPromptVersion(ranked.promptVersion());
        entity.setInputSummaryJson(json(input));
        entity.setCandidatesJson(json(ranked.candidates()));
        entity.setRecommendedJson(ranked.candidates().isEmpty() ? "{}" : json(ranked.candidates().get(0)));
        entity.setExplanation("按科室、专科和在管负荷排序，未直接写入医生分配");
        entity.setExpiresAt(now.plusMinutes(30));
        entity.setConfidence(ranked.confidence());
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        return new DoctorRecommendation(
                text(shown.getId()),
                text(shown.getEncounterId()),
                ranked.candidates(),
                utc(shown.getExpiresAt()),
                shown.getConfidence()
        );
    }

    DoctorAssignmentService.ApplicationRecommendation storeApplicationRecommendation(
            InpatientApplicationEntity application,
            String departmentId,
            String specialtyCode,
            Boolean includeWorkload,
            Ranked ranked
    ) {
        LocalDateTime now = UtcTimes.now(clock);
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
        entity.setEngine(ranked.engine());
        entity.setModelName(ranked.modelName());
        entity.setPromptVersion(ranked.promptVersion());
        entity.setInputSummaryJson(json(input));
        entity.setCandidatesJson(json(ranked.candidates()));
        entity.setRecommendedJson(ranked.candidates().isEmpty() ? "{}" : json(ranked.candidates().get(0)));
        entity.setExplanation("申请级医生推荐：按科室、专科和在管负荷排序，未直接写入医生分配");
        entity.setExpiresAt(now.plusMinutes(30));
        entity.setConfidence(ranked.confidence());
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        DoctorRecommendation recommendation = new DoctorRecommendation(
                text(shown.getId()),
                null,
                ranked.candidates(),
                utc(shown.getExpiresAt()),
                shown.getConfidence()
        );
        return new DoctorAssignmentService.ApplicationRecommendation(recommendation, shown.getEngine());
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

    record Ranked(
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
