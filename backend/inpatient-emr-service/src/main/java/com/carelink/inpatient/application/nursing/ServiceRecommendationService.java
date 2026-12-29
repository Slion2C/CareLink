package com.carelink.inpatient.application.nursing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.discharge.DischargeRules;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceCandidate;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceConfirmItem;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceConfirmRequest;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceConfirmResult;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceRecommendation;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelAssessmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CriticalValueAlertEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelAssessmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CriticalValueAlertMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.session.SqlSession;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Phase 4（issue #23）按病情服务推荐：规则评分（诊断关键词/护理级别/分期/风险标记）
 * 出候选草稿，AI 只对白名单候选排序并给理由，失败降级 RULE（参考 Phase 2
 * TransferRecommendationService 的白名单重排+降级模式）；只写 ai_recommendation
 * 快照审计，不落业务库。人工确认后才生成 execution_task（PENDING），忽略即不调用确认；
 * 确认时同步按服务目录价生成费用行（问题 2），任务跳过/取消后由费用侧作废退费。
 */
@Service
public class ServiceRecommendationService {

    static final String TYPE_NURSING_SERVICE = "NURSING_SERVICE";
    private static final Set<String> RECOMMENDABLE_STATUSES = Set.of("IN_HOSPITAL", "PENDING_DISCHARGE");
    private static final int MAX_CANDIDATES = 8;
    private static final int MIN_SCORE = 20;

    private final InpatientEncounterRepository encounterRepository;
    private final InpatientApplicationMapper applicationMapper;
    private final CareLevelMapper careLevelMapper;
    private final CareLevelAssessmentMapper assessmentMapper;
    private final CriticalValueAlertMapper criticalValueMapper;
    private final ExecutionTaskMapper taskMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final InsuranceSplitService insuranceSplit;
    private final AiRecommendationMapper recommendationMapper;
    private final WardRepository wardRepository;
    private com.carelink.inpatient.application.port.StaffPort staffPort;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStaffPort(com.carelink.inpatient.application.port.StaffPort staffPort) {
        this.staffPort = staffPort;
    }
    private final AiPort aiPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ServiceRecommendationService(
            InpatientEncounterRepository encounterRepository,
            InpatientApplicationMapper applicationMapper,
            CareLevelMapper careLevelMapper,
            CareLevelAssessmentMapper assessmentMapper,
            CriticalValueAlertMapper criticalValueMapper,
            ExecutionTaskMapper taskMapper,
            InpatientChargeItemMapper chargeMapper,
            InsuranceSplitService insuranceSplit,
            AiRecommendationMapper recommendationMapper,
            WardRepository wardRepository,
            AiPort aiPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.encounterRepository = encounterRepository;
        this.applicationMapper = applicationMapper;
        this.careLevelMapper = careLevelMapper;
        this.assessmentMapper = assessmentMapper;
        this.criticalValueMapper = criticalValueMapper;
        this.taskMapper = taskMapper;
        this.chargeMapper = chargeMapper;
        this.insuranceSplit = insuranceSplit;
        this.recommendationMapper = recommendationMapper;
        this.wardRepository = wardRepository;
        this.aiPort = aiPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public ServiceRecommendation recommend(String encounterId, String idempotencyKey) {
        AuthenticatedActor actor = requireClinicalActor();
        long id = CareLevelAssessmentService.requiredId(encounterId, "住院记录编号");
        return idempotencyGuard.execute(actor.userId(), "SERVICE-REC:" + id, idempotencyKey,
                "{}", () -> recommendInternal(actor, id));
    }

    public ServiceConfirmResult confirm(
            String encounterId,
            String idempotencyKey,
            ServiceConfirmRequest command
    ) {
        AuthenticatedActor actor = requireClinicalActor();
        long id = CareLevelAssessmentService.requiredId(encounterId, "住院记录编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long recommendationId = CareLevelAssessmentService.requiredId(command.recommendationId(), "推荐编号");
        if (command.items() == null || command.items().isEmpty()) {
            throw new DomainExceptions.ValidationException("确认的服务不能为空");
        }
        return idempotencyGuard.execute(actor.userId(), "SERVICE-REC-CONFIRM:" + id, idempotencyKey,
                canonical(command), () -> write(() -> confirmLocked(actor, id, recommendationId, command.items())));
    }

    private static AuthenticatedActor requireClinicalActor() {
        return ActorContext.requireRole(
                RoleCode.NURSE, RoleCode.HEAD_NURSE,
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
    }

    private ServiceRecommendation recommendInternal(AuthenticatedActor actor, long encounterId) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWardScope(actor, encounter);
        if (!RECOMMENDABLE_STATUSES.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院或待出院记录可以生成服务推荐");
        }
        Context context = contextOf(encounter);
        List<Draft> drafts = score(context);
        Ranked ranked = rerankWithAi(encounter, context, drafts);
        return write(() -> store(actor, encounter, context, ranked));
    }

    /** 评分上下文：诊断文本、当前护理级别、当前分期（最新评估优先，否则按住院天数建议）、风险标记。 */
    private Context contextOf(InpatientEncounterEntity encounter) {
        InpatientApplicationEntity application = encounter.getApplicationId() == null
                ? null : applicationMapper.selectById(encounter.getApplicationId());
        StringBuilder diagnosis = new StringBuilder();
        appendText(diagnosis, encounter.getAdmissionDiagnosisName());
        if (application != null) {
            appendText(diagnosis, application.getPreliminaryDiagnosisName());
            appendText(diagnosis, application.getAdmissionReason());
        }
        CareLevelEntity level = encounter.getCareLevelId() == null
                ? null : careLevelMapper.selectById(encounter.getCareLevelId());
        CareLevelAssessmentEntity latest = assessmentMapper.selectOne(
                new LambdaQueryWrapper<CareLevelAssessmentEntity>()
                        .eq(CareLevelAssessmentEntity::getEncounterId, encounter.getId())
                        .orderByDesc(CareLevelAssessmentEntity::getEffectiveDate)
                        .orderByDesc(CareLevelAssessmentEntity::getAssessedAt)
                        .orderByDesc(CareLevelAssessmentEntity::getId)
                        .last("LIMIT 1"));
        String stage = latest != null && latest.getStage() != null
                ? latest.getStage()
                : CareLevelAssessmentService.suggestedStage(encounter, clock);
        Long unacked = criticalValueMapper.selectCount(new LambdaQueryWrapper<CriticalValueAlertEntity>()
                .eq(CriticalValueAlertEntity::getEncounterId, encounter.getId())
                .eq(CriticalValueAlertEntity::getStatus, "UNACKED"));
        boolean isolation = application != null
                && application.getIsolationRequired() != null && application.getIsolationRequired() != 0;
        return new Context(
                diagnosis.toString(),
                level,
                stage,
                encounter.getSeverity() == null ? "STABLE" : encounter.getSeverity(),
                unacked != null && unacked > 0,
                isolation
        );
    }

    private List<Draft> score(Context context) {
        List<Draft> drafts = new ArrayList<>();
        for (NursingServiceCatalog.Entry entry : NursingServiceCatalog.ENTRIES) {
            Draft draft = new Draft(entry);
            scoreDiagnosis(context, draft);
            scoreCareLevel(context, draft);
            scoreStage(context, draft);
            scoreRisk(context, draft);
            // 住院常规护理基线：跌倒预防与健康宣教对所有在院患者默认建议。
            if ("FALL_PREVENTION".equals(entry.serviceCode())) {
                draft.add(25, "住院患者跌倒风险常规评估");
            }
            if ("HEALTH_EDUCATION".equals(entry.serviceCode())) {
                draft.add(20, "住院期间常规健康宣教");
            }
            draft.score = Math.max(0, Math.min(100, draft.score));
            if (draft.score >= MIN_SCORE) {
                if (draft.reasons.isEmpty()) {
                    draft.reasons.add("结合当前护理级别与住院分期的常规护理建议");
                }
                drafts.add(draft);
            }
        }
        drafts.sort(Comparator.comparingInt((Draft draft) -> draft.score).reversed()
                .thenComparing(draft -> draft.entry.serviceCode()));
        return drafts.size() > MAX_CANDIDATES
                ? new ArrayList<>(drafts.subList(0, MAX_CANDIDATES)) : drafts;
    }

    private void scoreDiagnosis(Context context, Draft draft) {
        for (String keyword : draft.entry.diagnosisKeywords()) {
            if (context.diagnosis.contains(keyword)) {
                draft.add(45, "诊断/入院原因含「" + keyword + "」，与该服务适应症匹配");
                return;
            }
        }
    }

    /** 级别越高（levelOrder 越小）越偏向监护与基础护理；三级护理偏向宣教/康复。 */
    private void scoreCareLevel(Context context, Draft draft) {
        if (context.level == null) {
            return;
        }
        int order = context.level.getLevelOrder() == null ? 3 : context.level.getLevelOrder();
        String name = context.level.getLevelName() == null ? "当前护理级别" : context.level.getLevelName();
        if (order <= 2) {
            switch (draft.entry.category()) {
                case "MONITORING" -> draft.add(25, name + "需加强病情监测");
                case "NURSING" -> draft.add(20, name + "需落实基础护理");
                default -> {
                }
            }
        } else if (order >= 4 && "EDUCATION".equals(draft.entry.category())) {
            draft.add(15, name + "以健康宣教与康复指导为主");
        }
    }

    private void scoreStage(Context context, Draft draft) {
        switch (context.stage) {
            case CareLevelAssessmentService.STAGE_EARLY -> {
                if ("MONITORING".equals(draft.entry.category())) {
                    draft.add(15, "住院早期病情未稳，加强监测");
                }
                if ("PAIN_ASSESSMENT".equals(draft.entry.serviceCode())) {
                    draft.add(10, "住院早期关注疼痛变化");
                }
            }
            case CareLevelAssessmentService.STAGE_PROGRESSIVE -> {
                if ("TREATMENT".equals(draft.entry.category())) {
                    draft.add(10, "治疗推进期落实治疗性护理");
                }
                if ("REHAB_GUIDANCE".equals(draft.entry.serviceCode())) {
                    draft.add(10, "治疗推进期同步康复指导");
                }
            }
            case CareLevelAssessmentService.STAGE_LATE -> {
                if ("EDUCATION".equals(draft.entry.category())) {
                    draft.add(20, "住院后期以出院宣教与康复指导为主");
                }
                if ("FALL_PREVENTION".equals(draft.entry.serviceCode())
                        || "PRESSURE_ULCER_PREVENTION".equals(draft.entry.serviceCode())) {
                    draft.add(10, "住院后期持续预防跌倒与压疮");
                }
            }
            default -> {
            }
        }
    }

    private void scoreRisk(Context context, Draft draft) {
        if ("CRITICAL".equals(context.severity) || "SERIOUS".equals(context.severity)) {
            if ("MONITORING".equals(draft.entry.category())) {
                draft.add(25, "病情等级较高，需密切监测");
            }
            if ("TURNING".equals(draft.entry.serviceCode()) || "ORAL_CARE".equals(draft.entry.serviceCode())) {
                draft.add(15, "病情等级较高，基础护理需加强");
            }
        }
        if (context.unackedCritical
                && ("ECG_MONITORING".equals(draft.entry.serviceCode())
                || "VITAL_SIGNS_MONITORING".equals(draft.entry.serviceCode()))) {
            draft.add(30, "存在未签收危急值，需加强监测");
        }
        if (context.isolation
                && ("ORAL_CARE".equals(draft.entry.serviceCode())
                || "PERINEAL_CARE".equals(draft.entry.serviceCode()))) {
            draft.add(15, "隔离患者加强基础护理与感染防控");
        }
    }

    /**
     * AI 只排序/给理由：白名单校验 serviceCode，任何异常或空结果降级 RULE。
     * engine 如实标注排序来源（与调配推荐一致）：无候选 NONE（前端不显示排序来源）；
     * AI 顺序与规则顺序不同才 HYBRID 并展示 AI 理由，顺序相同如实标 RULE 且不展示 AI 理由。
     * 分数始终为规则分，不因标注改变。
     */
    private Ranked rerankWithAi(InpatientEncounterEntity encounter, Context context, List<Draft> drafts) {
        List<ServiceCandidate> ruleOrder = drafts.stream().map(Draft::toCandidate).toList();
        if (drafts.isEmpty()) {
            return new Ranked(ruleOrder, "NONE", null, null, new BigDecimal("0.000"));
        }
        try {
            ObjectNode input = objectMapper.createObjectNode();
            input.put("encounterId", CareLevelAssessmentService.text(encounter.getId()));
            input.put("recommendationType", TYPE_NURSING_SERVICE);
            ObjectNode patient = input.putObject("patient");
            patient.put("diagnosisName", encounter.getAdmissionDiagnosisName());
            patient.put("severity", context.severity);
            patient.put("careLevelName", context.level == null ? null : context.level.getLevelName());
            patient.put("stage", context.stage);
            var codes = input.putArray("candidateServiceCodes");
            var profiles = input.putArray("candidates");
            Set<String> allowed = new LinkedHashSet<>();
            for (Draft draft : drafts) {
                codes.add(draft.entry.serviceCode());
                allowed.add(draft.entry.serviceCode());
                ObjectNode profile = profiles.addObject();
                profile.put("serviceCode", draft.entry.serviceCode());
                profile.put("serviceName", draft.entry.serviceName());
                profile.put("category", draft.entry.category());
                profile.put("ruleScore", draft.score);
                profile.put("unitPrice", draft.entry.unitPrice());
            }
            // 无专用 AI scene，复用 PATHWAY_RECOMMEND 结构化推荐场景（与 Phase 2 一致）。
            AiPort.AiStructuredResponse response = aiPort.structured(new AiPort.AiStructuredRequest(
                    "nursing-service-" + encounter.getId() + "-" + clock.millis(),
                    AiPort.InpatientAiScene.PATHWAY_RECOMMEND,
                    "1",
                    input
            ));
            LinkedHashSet<String> known = new LinkedHashSet<>();
            Map<String, String> aiReasons = new HashMap<>();
            collectServiceOrder(response == null ? null : response.output(), known, allowed, aiReasons);
            if (known.isEmpty()) {
                return new Ranked(ruleOrder, "RULE", null, null, new BigDecimal("0.550"));
            }
            Map<String, Draft> byCode = new LinkedHashMap<>();
            for (Draft draft : drafts) {
                byCode.put(draft.entry.serviceCode(), draft);
            }
            List<Draft> ordered = new ArrayList<>();
            for (String code : known) {
                Draft draft = byCode.remove(code);
                if (draft != null) {
                    ordered.add(draft);
                }
            }
            ordered.addAll(byCode.values());
            String model = response == null ? null : clip(response.modelVersion(), 64);
            String prompt = response == null ? null : clip(response.promptVersion(), 32);
            List<String> ruleCodes = drafts.stream().map(draft -> draft.entry.serviceCode()).toList();
            List<String> orderedCodes = ordered.stream().map(draft -> draft.entry.serviceCode()).toList();
            if (orderedCodes.equals(ruleCodes)) {
                // AI 顺序与规则顺序完全一致：如实标规则排序，不展示 AI 理由（模型信息留痕审计）
                return new Ranked(ruleOrder, "RULE", model, prompt, new BigDecimal("0.550"));
            }
            for (Draft draft : ordered) {
                String reason = aiReasons.get(draft.entry.serviceCode());
                if (reason != null && !reason.isBlank()) {
                    draft.reasons.add("AI排序：" + clip(reason.trim(), 200));
                }
            }
            return new Ranked(ordered.stream().map(Draft::toCandidate).toList(),
                    "HYBRID", model, prompt, new BigDecimal("0.800"));
        } catch (RuntimeException ex) {
            return new Ranked(ruleOrder, "RULE", null, null, new BigDecimal("0.550"));
        }
    }

    /** 宽容解析：递归收集对象中的 serviceCode 顺序及同对象 reason 文本；纯字符串数组亦可。 */
    private void collectServiceOrder(JsonNode node, Set<String> into, Set<String> allowed, Map<String, String> reasons) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            JsonNode codeNode = node.get("serviceCode");
            if (codeNode != null && codeNode.isValueNode()) {
                String code = codeNode.asText();
                if (allowed.contains(code)) {
                    into.add(code);
                    for (String field : List.of("reason", "explanation", "rationale")) {
                        JsonNode reason = node.get(field);
                        if (reason != null && reason.isTextual() && !reason.asText().isBlank()) {
                            reasons.putIfAbsent(code, reason.asText());
                            break;
                        }
                    }
                }
            }
            node.fields().forEachRemaining(entry -> {
                if (!"serviceCode".equals(entry.getKey())) {
                    collectServiceOrder(entry.getValue(), into, allowed, reasons);
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> {
                if (child.isTextual() && allowed.contains(child.asText())) {
                    into.add(child.asText());
                } else {
                    collectServiceOrder(child, into, allowed, reasons);
                }
            });
        }
    }

    private ServiceRecommendation store(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            Context context,
            Ranked ranked
    ) {
        sqlSession.clearCache();
        InpatientEncounterEntity fresh = requireEncounter(encounter.getId());
        if (!RECOMMENDABLE_STATUSES.contains(fresh.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院或待出院记录可以生成服务推荐");
        }
        LocalDateTime now = utcNow();
        Long actorId = CareLevelAssessmentService.actorId(actor);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("encounterId", CareLevelAssessmentService.text(encounter.getId()));
        input.put("diagnosisName", encounter.getAdmissionDiagnosisName());
        input.put("severity", context.severity);
        input.put("careLevelId", CareLevelAssessmentService.text(encounter.getCareLevelId()));
        input.put("stage", context.stage);
        input.put("unackedCritical", context.unackedCritical);
        input.put("isolationRequired", context.isolation);
        AiRecommendationEntity entity = new AiRecommendationEntity();
        entity.setVersion(0);
        entity.setEncounterId(encounter.getId());
        entity.setRecommendationType(TYPE_NURSING_SERVICE);
        entity.setStatus("GENERATED");
        entity.setEngine(ranked.engine);
        entity.setModelName(ranked.modelName);
        entity.setPromptVersion(ranked.promptVersion);
        entity.setInputSummaryJson(json(input));
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("candidates", ranked.candidates);
        entity.setCandidatesJson(json(snapshot));
        entity.setRecommendedJson(ranked.candidates.isEmpty() ? "{}" : json(ranked.candidates.get(0)));
        entity.setExplanation("按病情服务推荐：规则评分后排序（AI 仅排序/理由），仅为草稿，确认后才生成护理任务");
        entity.setExpiresAt(now.plusMinutes(30));
        entity.setConfidence(ranked.confidence);
        entity.setCreatedBy(actorId);
        entity.setUpdatedBy(actorId);
        recommendationMapper.insert(entity);
        sqlSession.clearCache();
        AiRecommendationEntity stored = recommendationMapper.selectById(entity.getId());
        AiRecommendationEntity shown = stored == null ? entity : stored;
        return new ServiceRecommendation(
                CareLevelAssessmentService.text(shown.getId()),
                shown.getEngine(),
                utc(shown.getCreatedAt() == null ? now : shown.getCreatedAt()),
                utc(shown.getExpiresAt()),
                ranked.candidates
        );
    }

    private ServiceConfirmResult confirmLocked(
            AuthenticatedActor actor,
            long encounterId,
            long recommendationId,
            List<ServiceConfirmItem> items
    ) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = lockEncounter(encounterId);
        assertWardScope(actor, encounter);
        if (!RECOMMENDABLE_STATUSES.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院或待出院记录可以确认服务推荐");
        }
        if (encounter.getWardId() == null) {
            throw new DomainExceptions.StateConflictException("患者尚未分配病区，不能生成护理任务");
        }
        AiRecommendationEntity recommendation = recommendationMapper.selectOne(
                new LambdaQueryWrapper<AiRecommendationEntity>()
                        .eq(AiRecommendationEntity::getId, recommendationId)
                        .last("FOR UPDATE"));
        if (recommendation == null
                || !TYPE_NURSING_SERVICE.equals(recommendation.getRecommendationType())
                || !Long.valueOf(encounterId).equals(recommendation.getEncounterId())) {
            throw new DomainExceptions.ResourceNotFoundException("服务推荐不存在");
        }
        if ("ACCEPTED".equals(recommendation.getStatus())) {
            throw new DomainExceptions.StateConflictException("该推荐已确认生成任务，不能重复确认");
        }
        if (recommendation.getExpiresAt() != null && !recommendation.getExpiresAt().isAfter(utcNow())) {
            throw new DomainExceptions.StateConflictException("该推荐已过期，请重新生成");
        }
        Map<String, ServiceCandidate> candidates = snapshotCandidates(recommendation);
        List<ServiceConfirmItem> deduped = dedupeItems(items);
        LocalDateTime now = utcNow();
        Long actorId = CareLevelAssessmentService.actorId(actor);
        List<String> createdTaskIds = new ArrayList<>();
        for (ServiceConfirmItem item : deduped) {
            ServiceCandidate candidate = candidates.get(item.serviceCode());
            if (candidate == null) {
                throw new DomainExceptions.ValidationException(
                        "服务不在本次推荐候选中：" + item.serviceCode());
            }
            String frequency = item.frequency() == null || item.frequency().isBlank()
                    ? candidate.suggestedFrequency() : item.frequency().trim();
            if (frequency != null && frequency.length() > 64) {
                throw new DomainExceptions.ValidationException("频次不能超过 64 字");
            }
            ExecutionTaskEntity task = new ExecutionTaskEntity();
            task.setVersion(0);
            // planId 为空：推荐确认任务不源于医嘱执行计划（V11 已放开 plan_id 可空，
            // uk_task_plan 对多行 NULL 不冲突）；来源在 description 中留痕。
            task.setPlanId(null);
            task.setEncounterId(encounterId);
            task.setWardId(encounter.getWardId());
            task.setTaskType(taskTypeOf(candidate.category()));
            task.setTitle(candidate.serviceName());
            task.setDescription("频次：" + frequency
                    + "；来源：按病情服务推荐（推荐编号 " + recommendationId + "，服务编码 "
                    + candidate.serviceCode() + "），经人工确认生成，待护士长分派");
            task.setPlannedAt(now);
            task.setStatus("PENDING");
            task.setHighRisk(0);
            task.setPoints(new BigDecimal("1.00"));
            task.setCreatedBy(actorId);
            task.setUpdatedBy(actorId);
            taskMapper.insert(task);
            createdTaskIds.add(CareLevelAssessmentService.text(task.getId()));
            createServiceCharge(encounter, task, candidate, actorId);
        }
        recommendation.setStatus("ACCEPTED");
        recommendation.setAcceptedBy(actorId);
        recommendation.setAcceptedAt(now);
        recommendation.setAcceptedResultId(createdTaskIds.isEmpty()
                ? null : Long.valueOf(createdTaskIds.get(0)));
        recommendation.setUpdatedBy(actorId);
        if (recommendationMapper.updateById(recommendation) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("推荐版本已变化");
        }
        return new ServiceConfirmResult(List.copyOf(createdTaskIds), createdTaskIds.size());
    }

    /**
     * 确认生成任务时同步计费（问题 2：此前只生成任务、服务费少收）。
     * 价格/单位/分类以服务端服务目录为准（前端与快照不传价），目录无此编码时
     * 回退快照候选值；数量 1 个目录单位，零价服务不产生费用行。
     * 防重复计费三层：确认幂等键重放、推荐 ACCEPTED 后重复确认 409、
     * chargeKey=SVC-TASK-{taskId} 唯一（uk_charge_key）且插入前查重。
     * 分类与医保拆分复用 Phase 3 ChargeCatalog/InsuranceSplitService 同步落库；
     * 任务跳过/取消/患者拒绝的退费由 ChargeService 费用入口同步作废。
     */
    private void createServiceCharge(
            InpatientEncounterEntity encounter,
            ExecutionTaskEntity task,
            ServiceCandidate candidate,
            Long actorId
    ) {
        NursingServiceCatalog.Entry entry = NursingServiceCatalog.byCode(candidate.serviceCode());
        BigDecimal unitPrice = entry != null ? entry.unitPrice() : candidate.unitPrice();
        if (!NursingServiceCatalog.billable(unitPrice)) {
            return;
        }
        String chargeKey = NursingServiceCatalog.chargeKey(task.getId());
        Long existing = chargeMapper.selectCount(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getChargeKey, chargeKey));
        if (existing != null && existing > 0) {
            return;
        }
        BigDecimal price = DischargeRules.money(unitPrice);
        InpatientChargeItemEntity charge = new InpatientChargeItemEntity();
        charge.setVersion(0);
        charge.setChargeKey(chargeKey);
        charge.setEncounterId(encounter.getId());
        charge.setSourceType(NursingServiceCatalog.CHARGE_SOURCE_TYPE);
        charge.setSourceId(task.getId());
        charge.setItemCode(candidate.serviceCode());
        charge.setItemName(entry != null ? entry.serviceName() : candidate.serviceName());
        charge.setQuantity(new BigDecimal("1.000"));
        charge.setUnit(entry != null ? entry.unit() : candidate.unit());
        charge.setUnitPrice(price);
        charge.setAmount(price);
        charge.setChargeDate(java.time.LocalDate.now(clock.withZone(DischargeRules.BUSINESS_ZONE)));
        charge.setStatus(DischargeRules.UNBILLED);
        insuranceSplit.apply(charge, encounter.getInsuranceType(),
                NursingServiceCatalog.chargeEntry(entry != null ? entry.category() : candidate.category()));
        charge.setCreatedBy(actorId);
        charge.setUpdatedBy(actorId);
        chargeMapper.insert(charge);
    }

    /** 确认白名单以推荐快照为准，不接受快照外服务编码。 */
    private Map<String, ServiceCandidate> snapshotCandidates(AiRecommendationEntity recommendation) {
        Map<String, ServiceCandidate> candidates = new LinkedHashMap<>();
        try {
            // JSON 列读出可能被再转义成字符串，统一经 ConfigJson.read 解析一次。
            JsonNode root = ConfigJson.read(objectMapper, recommendation.getCandidatesJson());
            for (JsonNode node : (root == null ? objectMapper.createObjectNode() : root).path("candidates")) {
                ServiceCandidate candidate = objectMapper.treeToValue(node, ServiceCandidate.class);
                if (candidate != null && candidate.serviceCode() != null) {
                    candidates.put(candidate.serviceCode(), candidate);
                }
            }
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.StateConflictException("推荐快照无法解析，请重新生成");
        }
        return candidates;
    }

    private List<ServiceConfirmItem> dedupeItems(List<ServiceConfirmItem> items) {
        Map<String, ServiceConfirmItem> deduped = new LinkedHashMap<>();
        for (ServiceConfirmItem item : items) {
            if (item == null || item.serviceCode() == null || item.serviceCode().isBlank()) {
                throw new DomainExceptions.ValidationException("服务编码不能为空");
            }
            String code = item.serviceCode().trim();
            if (deduped.putIfAbsent(code, new ServiceConfirmItem(code, item.frequency())) != null) {
                throw new DomainExceptions.ValidationException("确认的服务不能重复：" + code);
            }
        }
        return List.copyOf(deduped.values());
    }

    /** execution_task.task_type 枚举映射：治疗性护理归 NURSING_CARE。 */
    private static String taskTypeOf(String category) {
        return switch (category == null ? "" : category) {
            case "MONITORING" -> "MONITORING";
            case "EDUCATION" -> "EDUCATION";
            default -> "NURSING_CARE";
        };
    }

    private void assertWardScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        // 护士长 wardIds 未下发：管理本地 ACTIVE 病区（护理入口）
        if (ward != null && com.carelink.inpatient.application.emr.ClinicalAccess
                .canManageLocalWard(actor, ward.getStatus())) {
            return;
        }
        String wardCode = ward == null ? null : ward.getWardCode();
        com.carelink.inpatient.application.emr.ClinicalAccess.assertWardOrResponsible(
                actor, encounter, wardCode, staffPort, "无权访问该病区患者的服务推荐");
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientEncounterEntity lockEncounter(long id) {
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, id)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private String json(Object value) {
        JsonNode node = value == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(value);
        String raw = ConfigJson.write(objectMapper, node);
        return raw == null || raw.isBlank() ? "{}" : raw;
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

    private static void appendText(StringBuilder target, String text) {
        if (text != null && !text.isBlank()) {
            target.append(text).append(' ');
        }
    }

    private static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    private record Context(
            String diagnosis,
            CareLevelEntity level,
            String stage,
            String severity,
            boolean unackedCritical,
            boolean isolation
    ) {
    }

    private record Ranked(
            List<ServiceCandidate> candidates,
            String engine,
            String modelName,
            String promptVersion,
            BigDecimal confidence
    ) {
    }

    private static final class Draft {
        private final NursingServiceCatalog.Entry entry;
        private int score;
        private final List<String> reasons = new ArrayList<>();

        private Draft(NursingServiceCatalog.Entry entry) {
            this.entry = entry;
        }

        private void add(int points, String reason) {
            score += points;
            if (!reasons.contains(reason)) {
                reasons.add(reason);
            }
        }

        private ServiceCandidate toCandidate() {
            return new ServiceCandidate(
                    entry.serviceCode(),
                    entry.serviceName(),
                    entry.category(),
                    entry.unitPrice(),
                    entry.unit(),
                    score,
                    List.copyOf(reasons),
                    entry.suggestedFrequency()
            );
        }
    }
}
