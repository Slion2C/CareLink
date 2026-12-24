package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.ai.AiModels.AiRecommendation;
import com.carelink.inpatient.application.ai.AiModels.OrderPreReviewRequest;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.infrastructure.integration.port.AiPort.InpatientAiScene;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.AllergyItem;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.AllergyProfile;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.PharmacyPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AiRecommendationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

@Service
public class OrderPreReviewService {

    private static final Set<String> SKIPPED = Set.of("EXCLUDED", "REFUTED", "INACTIVE", "REVOKED");

    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final WardMapper wardMapper;
    private final AiRecommendationMapper recommendationMapper;
    private final PatientPort patientPort;
    private final PharmacyPort pharmacyPort;
    private final AiPort aiPort;
    private final RagKnowledgeService ragKnowledgeService;
    private final IdempotencyGuard idempotencyGuard;
    private final AiWrites writes;

    public OrderPreReviewService(
            InpatientOrderMapper orderMapper,
            OrderItemMapper orderItemMapper,
            InpatientEncounterMapper encounterMapper,
            WardMapper wardMapper,
            AiRecommendationMapper recommendationMapper,
            PatientPort patientPort,
            PharmacyPort pharmacyPort,
            AiPort aiPort,
            RagKnowledgeService ragKnowledgeService,
            IdempotencyGuard idempotencyGuard,
            AiWrites writes
    ) {
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.recommendationMapper = recommendationMapper;
        this.patientPort = patientPort;
        this.pharmacyPort = pharmacyPort;
        this.aiPort = aiPort;
        this.ragKnowledgeService = ragKnowledgeService;
        this.idempotencyGuard = idempotencyGuard;
        this.writes = writes;
    }

    public AiRecommendation review(String encounterId, String idempotencyKey, OrderPreReviewRequest command) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        if (command == null || command.orderId() == null || command.orderId().isBlank()) {
            throw new DomainExceptions.ValidationException("医嘱编号不能为空");
        }
        long encounterIdValue = EmrIds.parse(encounterId, "住院编号");
        long orderId = EmrIds.parse(command.orderId(), "医嘱编号");
        InpatientEncounterEntity encounter = requireEncounter(encounterIdValue);
        assertScope(actor, encounter);
        InpatientOrderEntity order = requireOrder(orderId);
        if (!Objects.equals(order.getEncounterId(), encounter.getId())) {
            throw new DomainExceptions.ResourceNotFoundException("医嘱不属于当前住院记录");
        }
        List<OrderItemEntity> items = itemsOf(orderId);
        String orderStatus = order.getStatus();
        return idempotencyGuard.execute(actor.userId(), "G-08:" + orderId, idempotencyKey, writes.json(command), () -> {
            ReviewFacts facts = reviewOutside(encounter, items, command.focus());
            return writes.write(() -> persist(actor, encounter, orderId, orderStatus, items, facts));
        });
    }

    private ReviewFacts reviewOutside(InpatientEncounterEntity encounter, List<OrderItemEntity> items, String focus) {
        String patientId = EmrIds.text(encounter.getPatientId());
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, access);
        List<String> secrets = new ArrayList<>();
        if (patient.patientName() != null) {
            secrets.add(patient.patientName());
        }
        AllergyProfile allergies;
        boolean allergyUnavailable = false;
        try {
            allergies = patientPort.getAllergies(patientId, access);
            if (allergies == null) {
                throw new DomainExceptions.ExternalServiceException("过敏查询返回空响应");
            }
        } catch (DomainExceptions.ExternalServiceException ex) {
            allergies = null;
            allergyUnavailable = true;
        }
        List<PharmacyPort.DrugCheckItem> checks = new ArrayList<>();
        for (OrderItemEntity item : items) {
            checks.add(new PharmacyPort.DrugCheckItem(item.getItemCode(), item.getItemName()));
        }
        PharmacyPort.InteractionCheckResult interactions = pharmacyPort.checkInteractions(checks);
        StringBuilder ragQuery = new StringBuilder(focus == null ? "" : focus);
        if (allergies != null) {
            allergies.items().forEach(a -> ragQuery.append(' ').append(a.allergenName()).append(" 过敏 交叉"));
        }
        items.forEach(i -> ragQuery.append(' ').append(i.getItemName()));
        var retrieval = ragKnowledgeService.retrieve(ragQuery.toString(), encounter.getPatientId(), encounter.getId());
        ObjectNode input = writes.objectMapper.createObjectNode();
        input.put("encounterId", EmrIds.text(encounter.getId()));
        input.put("allergyUnavailable", allergyUnavailable);
        input.put("ragDegraded", retrieval.degraded());
        input.put("ragStatus", retrieval.status().name());
        input.put("hasHistory", retrieval.hasHistory());
        input.put("allergyStatus", allergies == null || allergies.allergyStatus() == null ? "" : allergies.allergyStatus());
        ArrayNode itemNode = input.putArray("items");
        for (OrderItemEntity item : items) {
            ObjectNode row = itemNode.addObject();
            row.put("itemCode", item.getItemCode() == null ? "" : item.getItemCode());
            row.put("itemName", EmrRedactor.redact(item.getItemName(), secrets));
            row.put("highRisk", item.getHighRisk() != null && item.getHighRisk() == 1);
            row.put("skinTestRequired", item.getSkinTestRequired() != null && item.getSkinTestRequired() == 1);
        }
        ArrayNode allergyNode = input.putArray("allergies");
        if (allergies != null) {
            for (AllergyItem allergy : allergies.items()) {
                ObjectNode row = allergyNode.addObject();
                row.put("name", EmrRedactor.redact(allergy.allergenName(), secrets));
                row.put("severity", allergy.severity() == null ? "" : allergy.severity());
                row.put("status", allergy.status() == null ? "" : allergy.status());
                row.put("statusLabel", AllergyStatusText.label(allergy.status()));
            }
        }
        String modelNote = "";
        String engine = "RULE";
        String modelName = "stub";
        try {
            AiStructuredResponse ai = aiPort.structured(new AiStructuredRequest(
                    TraceContext.currentTraceId(), InpatientAiScene.ORDER_REVIEW, "1", input));
            if (ai != null) {
                engine = "HYBRID";
                String version = ai.modelVersion();
                if (version != null && !version.isBlank()) {
                    modelName = version.trim();
                }
                if (ai.output() != null && ai.output().hasNonNull("explanation")) {
                    modelNote = ai.output().get("explanation").asText("");
                } else if (ai.output() != null) {
                    modelNote = ai.output().path("warnings").toString();
                }
            }
        } catch (DomainExceptions.ExternalServiceException ex) {
            modelNote = "模型预审不可用";
        } catch (RuntimeException ex) {
            modelNote = "模型预审不可用";
        }
        return new ReviewFacts(
                secrets,
                allergies,
                allergyUnavailable,
                interactions,
                focus,
                retrieval.degraded(),
                retrieval.guidelines(),
                EmrRedactor.redact(modelNote, secrets),
                engine,
                modelName
        );
    }

    private AiRecommendation persist(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            long orderId,
            String orderStatus,
            List<OrderItemEntity> originalItems,
            ReviewFacts facts
    ) {
        writes.refresh();
        InpatientOrderEntity fresh = requireOrder(orderId);
        if (!Objects.equals(fresh.getEncounterId(), encounter.getId())) {
            throw new DomainExceptions.ResourceNotFoundException("医嘱不属于当前住院记录");
        }
        if (!Objects.equals(fresh.getStatus(), orderStatus)) {
            throw new DomainExceptions.StateConflictException("医嘱状态已变化，请重新预审");
        }
        List<OrderItemEntity> items = itemsOf(orderId);
        if (items.isEmpty()) {
            items = originalItems;
        }
        String explanation = EmrRedactor.redact(explain(items, facts), facts.secrets());
        if (facts.modelNote() != null && !facts.modelNote().isBlank()) {
            explanation = explanation + "模型提示：" + facts.modelNote();
        }
        ObjectNode input = writes.objectMapper.createObjectNode();
        input.put("focus", facts.focus() == null ? "" : facts.focus());
        input.put("allergyUnavailable", facts.allergyUnavailable());
        input.put("ragDegraded", facts.ragDegraded());
        input.put("orderStatus", fresh.getStatus());
        ArrayNode candidates = writes.objectMapper.createArrayNode();
        candidates.add(explanation);
        ObjectNode recommended = writes.objectMapper.createObjectNode();
        recommended.put("action", explanation.contains("交叉") ? "HOLD" : "REVIEW");
        recommended.put("reason", explanation);
        AiRecommendationEntity row = new AiRecommendationEntity();
        row.setVersion(0);
        row.setEncounterId(encounter.getId());
        row.setRecommendationType("ORDER_PRE_REVIEW");
        row.setStatus("PROPOSED");
        row.setEngine(facts.engine());
        row.setModelName(facts.modelName() == null || facts.modelName().isBlank() ? "stub" : facts.modelName().trim());
        row.setPromptVersion("1");
        row.setInputSummaryJson(writes.json(input));
        row.setCandidatesJson(writes.json(candidates));
        row.setRecommendedJson(writes.json(recommended));
        row.setExplanation(explanation);
        row.setOrderId(orderId);
        row.setConfidence(new BigDecimal(explanation.contains("交叉") ? "0.200" : "0.800"));
        row.setCreatedBy(EmrIds.actorId(actor));
        row.setUpdatedBy(EmrIds.actorId(actor));
        AiWrites.insert(() -> recommendationMapper.insert(row), "预审建议已存在");
        return new AiRecommendation(
                EmrIds.text(row.getId()),
                EmrIds.text(encounter.getId()),
                null,
                EmrIds.text(orderId),
                "ORDER_PRE_REVIEW",
                row.getStatus(),
                row.getEngine(),
                row.getModelName(),
                row.getPromptVersion(),
                ConfigJson.read(writes.objectMapper, row.getInputSummaryJson()),
                ConfigJson.read(writes.objectMapper, row.getCandidatesJson()),
                ConfigJson.read(writes.objectMapper, row.getRecommendedJson()),
                explanation,
                row.getConfidence(),
                null,
                null,
                null,
                null
        );
    }

    private String explain(List<OrderItemEntity> items, ReviewFacts facts) {
        StringBuilder builder = new StringBuilder();
        if (facts.allergyUnavailable() || facts.allergies() == null) {
            builder.append("过敏档案查询失败，不能按无过敏处理。");
        } else if ("UNKNOWN".equalsIgnoreCase(facts.allergies().allergyStatus())) {
            builder.append("过敏状态为 UNKNOWN，不能按无过敏处理。");
        }
        if (facts.allergies() != null) {
            for (AllergyItem allergy : facts.allergies().items()) {
                if (!blocking(allergy.status())) {
                    continue;
                }
                for (OrderItemEntity item : items) {
                    if (overlaps(item.getItemName(), allergy.allergenName()) || overlaps(item.getItemCode(), allergy.allergenName())) {
                        boolean confirmed = AllergyStatusText.isConfirmed(allergy.status());
                        builder.append(confirmed ? "过敏原" : "待核过敏原").append(allergy.allergenName());
                        if (!confirmed) {
                            builder.append("（").append(AllergyStatusText.label(allergy.status())).append("，未确认）");
                        }
                        builder.append("与医嘱项").append(item.getItemName())
                                .append("交叉，严重程度 ").append(allergy.severity() == null ? "未分级" : allergy.severity())
                                .append("。");
                    }
                }
            }
        }
        for (OrderItemEntity item : items) {
            if (item.getHighRisk() != null && item.getHighRisk() == 1) {
                builder.append(item.getItemName()).append("为高警示药品。");
            }
            if (item.getSkinTestRequired() != null && item.getSkinTestRequired() == 1
                    && (item.getSkinTestResult() == null || item.getSkinTestResult().isBlank()
                    || "PENDING".equalsIgnoreCase(item.getSkinTestResult()))) {
                builder.append(item.getItemName()).append("皮试未完成。");
            }
        }
        if (!facts.interactions().verified()) {
            builder.append("药品相互作用来源 ").append(facts.interactions().sourceLabel()).append("，尚未完成真实校验。");
        }
        if (facts.guidelineHits() != null) {
            for (RagRanking.GuidelineHit hit : facts.guidelineHits()) {
                if (hit.docCode() != null && hit.docCode().startsWith("ALLERGY")) {
                    builder.append("知识库依据：《").append(hit.title()).append("》。");
                }
            }
        }
        if (builder.isEmpty()) {
            builder.append("未发现需要拦截的过敏交叉，仍须医生确认。");
        }
        return builder.toString();
    }

    private static boolean blocking(String status) {
        if (status == null || status.isBlank()) {
            return true;
        }
        return !SKIPPED.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private static boolean overlaps(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        String a = left.trim().toLowerCase(Locale.ROOT);
        String b = right.trim().toLowerCase(Locale.ROOT);
        return !a.isEmpty() && !b.isEmpty() && (a.contains(b) || b.contains(a));
    }

    private void assertScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardMapper.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertCanRead(actor, encounter.getAdmittingDepartmentId(), encounter.getWardId(), wardCode);
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientOrderEntity requireOrder(long id) {
        InpatientOrderEntity order = orderMapper.selectById(id);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("医嘱不存在");
        }
        return order;
    }

    private List<OrderItemEntity> itemsOf(long orderId) {
        return orderItemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>().eq(OrderItemEntity::getOrderId, orderId));
    }

    private record ReviewFacts(
            List<String> secrets,
            AllergyProfile allergies,
            boolean allergyUnavailable,
            PharmacyPort.InteractionCheckResult interactions,
            String focus,
            boolean ragDegraded,
            List<RagRanking.GuidelineHit> guidelineHits,
            String modelNote,
            String engine,
            String modelName
    ) {
    }
}
