package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AiModels.ConfirmIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.IntentAction;
import com.carelink.inpatient.application.ai.AiModels.IntentResult;
import com.carelink.inpatient.application.ai.AiModels.ParseIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.ReasonRequest;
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
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ClinicalPathwayEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorIntentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PathwayItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PatientPathwayEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PatientPathwayItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ClinicalPathwayMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorIntentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PathwayItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientPathwayItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientPathwayMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class DoctorIntentService {

    private static final Pattern DRUG = Pattern.compile("开立(.+?)(?:临时医嘱|长期医嘱|医嘱|$)");
    private static final Set<String> OPEN = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");
    private static final Set<String> ACTION_TYPES = Set.of(
            "APPLY_PATHWAY", "CREATE_ORDER_DRAFT", "GENERATE_EMR", "PREPARE_DISCHARGE", "QUERY");

    private final DoctorIntentMapper intentMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final WardMapper wardMapper;
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final ClinicalPathwayMapper pathwayMapper;
    private final PathwayItemMapper pathwayItemMapper;
    private final PatientPathwayMapper patientPathwayMapper;
    private final PatientPathwayItemMapper patientPathwayItemMapper;
    private final StaffPort staffPort;
    private final PatientPort patientPort;
    private final AiPort aiPort;
    private final IdempotencyGuard idempotencyGuard;
    private final AiWrites writes;

    public DoctorIntentService(
            DoctorIntentMapper intentMapper,
            InpatientEncounterMapper encounterMapper,
            WardMapper wardMapper,
            InpatientOrderMapper orderMapper,
            OrderItemMapper orderItemMapper,
            ClinicalPathwayMapper pathwayMapper,
            PathwayItemMapper pathwayItemMapper,
            PatientPathwayMapper patientPathwayMapper,
            PatientPathwayItemMapper patientPathwayItemMapper,
            StaffPort staffPort,
            PatientPort patientPort,
            AiPort aiPort,
            IdempotencyGuard idempotencyGuard,
            AiWrites writes
    ) {
        this.intentMapper = intentMapper;
        this.encounterMapper = encounterMapper;
        this.wardMapper = wardMapper;
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.pathwayMapper = pathwayMapper;
        this.pathwayItemMapper = pathwayItemMapper;
        this.patientPathwayMapper = patientPathwayMapper;
        this.patientPathwayItemMapper = patientPathwayItemMapper;
        this.staffPort = staffPort;
        this.patientPort = patientPort;
        this.aiPort = aiPort;
        this.idempotencyGuard = idempotencyGuard;
        this.writes = writes;
    }

    public IntentResult parse(String encounterId, String idempotencyKey, ParseIntentRequest command) {
        AuthenticatedActor actor = doctor();
        if (command == null || command.utterance() == null || command.utterance().isBlank()) {
            throw new DomainExceptions.ValidationException("医生原话不能为空");
        }
        long encounterIdValue = EmrIds.parse(encounterId, "住院编号");
        InpatientEncounterEntity encounter = requireOpen(encounterIdValue);
        assertScope(actor, encounter);
        return idempotencyGuard.execute(actor.userId(), "G-04:" + encounterIdValue, idempotencyKey, writes.json(command), () -> {
            long doctorId = doctorId(actor, encounter.getAdmittingDepartmentId());
            List<String> secrets = secrets(encounter, doctorId);
            String utterance = EmrRedactor.redact(command.utterance().trim(), secrets);
            String contextRecordId = command.contextRecordId() == null || command.contextRecordId().isBlank()
                    ? null
                    : EmrRedactor.redact(command.contextRecordId().trim(), secrets);
            ObjectNode input = writes.objectMapper.createObjectNode();
            input.put("encounterId", EmrIds.text(encounter.getId()));
            input.put("utterance", utterance);
            if (contextRecordId != null) {
                input.put("contextRecordId", contextRecordId);
            }
            AiStructuredResponse ai = aiPort.structured(new AiStructuredRequest(
                    TraceContext.currentTraceId(), InpatientAiScene.DOCTOR_INTENT, "1", input));
            List<IntentAction> actions = mergeActions(ruleActions(utterance), ai, secrets);
            String modelName = resolveModelName(ai);
            return writes.write(() -> insertIntent(actor, doctorId, encounter, utterance, contextRecordId, actions, modelName));
        });
    }

    public IntentResult get(String intentId) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);
        DoctorIntentEntity row = requireIntent(EmrIds.parse(intentId, "意图编号"));
        assertScope(actor, requireEncounter(row.getEncounterId()));
        return toResult(row);
    }

    public IntentResult confirm(String intentId, String idempotencyKey, ConfirmIntentRequest command) {
        AuthenticatedActor actor = doctor();
        if (command == null || command.selectedActionIds() == null || command.selectedActionIds().isEmpty()) {
            throw new DomainExceptions.ValidationException("必须勾选至少一个动作");
        }
        long id = EmrIds.parse(intentId, "意图编号");
        DoctorIntentEntity preview = requireIntent(id);
        InpatientEncounterEntity encounter = requireEncounter(preview.getEncounterId());
        assertScope(actor, encounter);
        long doctorId = doctorId(actor, encounter.getAdmittingDepartmentId());
        return idempotencyGuard.execute(actor.userId(), "G-06:" + id, idempotencyKey, writes.json(command), () -> {
            Expired expired = writes.write(() -> confirmInside(actor, doctorId, id, command));
            if (expired.expired()) {
                throw new DomainExceptions.StateConflictException("医生意图已过期");
            }
            return expired.result();
        });
    }

    public IntentResult reject(String intentId, String idempotencyKey, ReasonRequest command) {
        AuthenticatedActor actor = doctor();
        if (command == null || command.reason() == null || command.reason().isBlank()) {
            throw new DomainExceptions.ValidationException("拒绝原因不能为空");
        }
        if (command.version() == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
        long id = EmrIds.parse(intentId, "意图编号");
        return idempotencyGuard.execute(actor.userId(), "G-07:" + id, idempotencyKey, writes.json(command), () ->
                writes.write(() -> {
                    writes.refresh();
                    DoctorIntentEntity row = lockIntent(id);
                    assertScope(actor, requireEncounter(row.getEncounterId()));
                    if (!Objects.equals(row.getVersion(), command.version().intValue())) {
                        throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE);
                    }
                    if (command.expectedStatus() != null && !command.expectedStatus().isBlank()
                            && !command.expectedStatus().equals(row.getStatus())) {
                        throw new DomainExceptions.StateConflictException("意图状态与期望不符");
                    }
                    if (!"PARSED".equals(row.getStatus())) {
                        throw new DomainExceptions.StateConflictException("当前意图不能拒绝");
                    }
                    row.setStatus("REJECTED");
                    row.setFailureReason(clip(command.reason(), 500));
                    row.setUpdatedBy(EmrIds.actorId(actor));
                    PersistenceFailures.update(() -> intentMapper.updateById(row), "意图状态冲突");
                    return toResult(row);
                }));
    }

    private Expired confirmInside(AuthenticatedActor actor, long doctorId, long id, ConfirmIntentRequest command) {
        writes.refresh();
        DoctorIntentEntity row = lockIntent(id);
        InpatientEncounterEntity encounter = requireEncounter(row.getEncounterId());
        assertScope(actor, encounter);
        if (!OPEN.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前住院状态不能执行意图");
        }
        if ("EXPIRED".equals(row.getStatus()) || (row.getExpiresAt() != null && row.getExpiresAt().isBefore(writes.now()))) {
            if (!"EXPIRED".equals(row.getStatus()) && "PARSED".equals(row.getStatus())) {
                row.setStatus("EXPIRED");
                row.setUpdatedBy(EmrIds.actorId(actor));
                PersistenceFailures.update(() -> intentMapper.updateById(row), "意图状态冲突");
            }
            return new Expired(true, null);
        }
        if (!"PARSED".equals(row.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前意图不能执行");
        }
        List<IntentAction> actions = readActions(row.getParsedJson());
        List<IntentAction> selected = new ArrayList<>();
        LinkedHashSet<String> actionIds = new LinkedHashSet<>();
        for (String actionId : command.selectedActionIds()) {
            if (actionId == null || actionId.isBlank() || !actionIds.add(actionId)) {
                continue;
            }
            IntentAction found = actions.stream().filter(action -> action.actionId().equals(actionId)).findFirst().orElse(null);
            if (found == null) {
                throw new DomainExceptions.ValidationException("勾选的动作不属于该意图");
            }
            selected.add(applyOverrides(found, command.overrides()));
        }
        if (selected.isEmpty()) {
            throw new DomainExceptions.ValidationException("必须勾选至少一个动作");
        }
        ObjectNode result = writes.objectMapper.createObjectNode();
        var executed = result.putArray("executed");
        Long pathwayId = null;
        for (IntentAction action : selected) {
            switch (action.type()) {
                case "CREATE_ORDER_DRAFT" -> {
                    long orderId = insertDraftOrder(actor, doctorId, encounter, row, action);
                    executed.addObject().put("type", action.type()).put("orderId", EmrIds.text(orderId)).put("status", "DRAFT");
                }
                case "APPLY_PATHWAY" -> {
                    pathwayId = insertPathway(actor, doctorId, encounter, row);
                    executed.addObject().put("type", action.type()).put("patientPathwayId", EmrIds.text(pathwayId));
                }
                case "GENERATE_EMR", "PREPARE_DISCHARGE", "QUERY" -> {
                    executed.addObject().put("type", action.type()).put("summary", summary(action.type()));
                }
                default -> throw new DomainExceptions.ValidationException("不支持的意图动作");
            }
        }
        LocalDateTime now = writes.now();
        row.setStatus("EXECUTED");
        row.setConfirmedAt(now);
        row.setExecutedAt(now);
        row.setResultJson(writes.json(result));
        row.setRelatedPatientPathwayId(pathwayId);
        row.setUpdatedBy(EmrIds.actorId(actor));
        PersistenceFailures.update(() -> intentMapper.updateById(row), "意图状态冲突");
        return new Expired(false, toResult(row));
    }

    private long insertDraftOrder(
            AuthenticatedActor actor,
            long doctorId,
            InpatientEncounterEntity encounter,
            DoctorIntentEntity intent,
            IntentAction action
    ) {
        String itemName = String.valueOf(action.parameters().getOrDefault("itemName", "未命名医嘱项"));
        String orderType = String.valueOf(action.parameters().getOrDefault("orderType", "STAT"));
        InpatientOrderEntity order = new InpatientOrderEntity();
        order.setVersion(0);
        order.setOrderNo("AI" + IdWorker.getIdStr());
        order.setEncounterId(encounter.getId());
        order.setDoctorId(doctorId);
        order.setOrderType(orderType);
        order.setStatus("DRAFT");
        order.setSource("AI_SUGGESTED");
        order.setRelatedIntentId(intent.getId());
        order.setStartTime(writes.now());
        order.setDebtBypassFlag(0);
        order.setIsVerbal(0);
        order.setCreatedBy(EmrIds.actorId(actor));
        order.setUpdatedBy(EmrIds.actorId(actor));
        AiWrites.insert(() -> orderMapper.insert(order), "医嘱号已存在");
        OrderItemEntity item = new OrderItemEntity();
        item.setVersion(0);
        item.setOrderId(order.getId());
        item.setItemType(String.valueOf(action.parameters().getOrDefault("itemType", "DRUG")));
        item.setItemCode(itemCode(itemName));
        item.setItemName(clip(itemName, 255));
        item.setQuantity(BigDecimal.ONE);
        String route = String.valueOf(action.parameters().getOrDefault("routeCode", ""));
        if (!route.isBlank()) item.setRouteCode(route);
        String freq = String.valueOf(action.parameters().getOrDefault("frequencyCode", ""));
        if (!freq.isBlank()) item.setFrequencyCode(freq);
        item.setStatus("ACTIVE");
        item.setHighRisk(0);
        item.setSkinTestRequired(0);
        item.setCreatedBy(EmrIds.actorId(actor));
        item.setUpdatedBy(EmrIds.actorId(actor));
        AiWrites.insert(() -> orderItemMapper.insert(item), "医嘱明细已存在");
        return order.getId();
    }

    private long insertPathway(AuthenticatedActor actor, long doctorId, InpatientEncounterEntity encounter, DoctorIntentEntity intent) {
        List<ClinicalPathwayEntity> pathways = pathwayMapper.selectList(new LambdaQueryWrapper<ClinicalPathwayEntity>()
                .eq(ClinicalPathwayEntity::getStatus, "ACTIVE")
                .last("LIMIT 1"));
        if (pathways.isEmpty()) {
            throw new DomainExceptions.StateConflictException("没有可启用的临床路径");
        }
        ClinicalPathwayEntity pathway = pathways.get(0);
        PatientPathwayEntity patientPathway = new PatientPathwayEntity();
        patientPathway.setVersion(0);
        patientPathway.setEncounterId(encounter.getId());
        patientPathway.setPathwayId(pathway.getId());
        patientPathway.setPathwayVersion(pathway.getPathwayVersion() == null ? "1" : clip(pathway.getPathwayVersion(), 16));
        patientPathway.setDiagnosisCode(pathway.getDiagnosisCode());
        patientPathway.setStatus("ACTIVE");
        patientPathway.setSource("AI_SUGGESTED");
        patientPathway.setStartedBy(doctorId);
        patientPathway.setStartedAt(writes.now());
        patientPathway.setDoctorIntentId(intent.getId());
        patientPathway.setCreatedBy(EmrIds.actorId(actor));
        patientPathway.setUpdatedBy(EmrIds.actorId(actor));
        AiWrites.insert(() -> patientPathwayMapper.insert(patientPathway), "患者路径已存在");
        List<PathwayItemEntity> items = pathwayItemMapper.selectList(new LambdaQueryWrapper<PathwayItemEntity>()
                .eq(PathwayItemEntity::getPathwayId, pathway.getId()));
        for (PathwayItemEntity source : items) {
            PatientPathwayItemEntity item = new PatientPathwayItemEntity();
            item.setVersion(0);
            item.setPatientPathwayId(patientPathway.getId());
            item.setPathwayItemId(source.getId());
            item.setTitle(clip(source.getTitle(), 255));
            item.setCategory(source.getCategory() == null ? "ORDER" : clip(source.getCategory(), 32));
            item.setStatus("PENDING");
            item.setCreatedBy(EmrIds.actorId(actor));
            item.setUpdatedBy(EmrIds.actorId(actor));
            AiWrites.insert(() -> patientPathwayItemMapper.insert(item), "患者路径项目已存在");
        }
        return patientPathway.getId();
    }

    private IntentResult insertIntent(
            AuthenticatedActor actor,
            long doctorId,
            InpatientEncounterEntity encounter,
            String utterance,
            String contextRecordId,
            List<IntentAction> actions,
            String modelName
    ) {
        DoctorIntentEntity row = new DoctorIntentEntity();
        row.setVersion(0);
        row.setEncounterId(encounter.getId());
        row.setDoctorId(doctorId);
        row.setUtterance(utterance);
        row.setIntentType(primaryType(actions));
        row.setStatus("PARSED");
        Map<String, Object> parsed = new LinkedHashMap<>();
        parsed.put("actions", actions);
        if (contextRecordId != null) {
            parsed.put("contextRecordId", contextRecordId);
        }
        row.setParsedJson(writes.json(parsed));
        row.setModelName(modelName == null || modelName.isBlank() ? "stub" : modelName.trim());
        row.setPromptVersion("1");
        row.setExpiresAt(writes.now().plusMinutes(30));
        row.setCreatedBy(EmrIds.actorId(actor));
        row.setUpdatedBy(EmrIds.actorId(actor));
        AiWrites.insert(() -> intentMapper.insert(row), "医生意图已存在");
        return toResult(row);
    }

    private List<String> secrets(InpatientEncounterEntity encounter, long doctorId) {
        List<String> secrets = new ArrayList<>();
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, EmrIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(EmrIds.text(encounter.getPatientId()), access);
        if (patient != null && patient.patientName() != null) {
            secrets.add(patient.patientName());
        }
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(doctorId), EmrIds.text(encounter.getAdmittingDepartmentId()));
        if (doctor.doctorName() != null) {
            secrets.add(doctor.doctorName());
        }
        if (doctor.employeeNo() != null) {
            secrets.add(doctor.employeeNo());
        }
        return secrets;
    }

    private static String resolveModelName(AiStructuredResponse ai) {
        String version = ai == null ? null : ai.modelVersion();
        return version == null || version.isBlank() ? "stub" : version.trim();
    }

    private List<IntentAction> mergeActions(List<IntentAction> rules, AiStructuredResponse ai, List<String> secrets) {
        List<IntentAction> merged = new ArrayList<>(rules);
        JsonNode output = ai == null ? null : ai.output();
        if (output == null || !output.path("actions").isArray()) {
            return merged;
        }
        int index = merged.size() + 1;
        for (JsonNode node : output.path("actions")) {
            String type = node.path("type").asText("");
            String aiItem = node.path("parameters").path("itemName").asText("");
            if (!ACTION_TYPES.contains(type) || merged.stream().anyMatch(action -> type.equals(action.type())
                    && aiItem.equals(String.valueOf(action.parameters().getOrDefault("itemName", ""))))) {
                continue;
            }
            String label = EmrRedactor.redact(node.path("label").asText(type), secrets);
            Map<String, Object> parameters = new LinkedHashMap<>();
            if (node.path("parameters").isObject()) {
                node.path("parameters").fields().forEachRemaining(entry ->
                        parameters.put(entry.getKey(), EmrRedactor.redact(entry.getValue().asText(""), secrets)));
            }
            merged.add(action(index++, type, label.isBlank() ? type : label, label, parameters));
        }
        return merged;
    }

    private IntentAction applyOverrides(IntentAction action, JsonNode overrides) {
        if (overrides == null || overrides.isNull() || !overrides.isObject()) {
            return action;
        }
        JsonNode patch = overrides.get(action.actionId());
        if (patch == null || !patch.isObject()) {
            return action;
        }
        Map<String, Object> parameters = new LinkedHashMap<>(action.parameters() == null ? Map.of() : action.parameters());
        patch.fields().forEachRemaining(entry -> parameters.put(entry.getKey(), writes.objectMapper.convertValue(entry.getValue(), Object.class)));
        return new IntentAction(
                action.actionId(),
                action.type(),
                action.label(),
                action.confidence(),
                action.requiresConfirmation(),
                action.evidence(),
                parameters
        );
    }

    private List<IntentAction> ruleActions(String utterance) {
        List<IntentAction> actions = new ArrayList<>();
        int index = 1;
        if (utterance.contains("临床路径") || utterance.contains("路径")) {
            actions.add(action(index++, "APPLY_PATHWAY", "按临床路径收治", utterance, Map.of("keyword", "路径")));
        }
        // 一段文字自动分块：按句号/分号/换行/顿号+动词切分，每块一条医嘱任务
        for (String segment : splitSegments(utterance)) {
            if (!(segment.contains("医嘱") || segment.contains("开立") || segment.contains("给予")
                    || segment.contains("口服") || segment.contains("静脉") || segment.contains("肌注")
                    || segment.contains("雾化") || segment.contains("检查") || segment.contains("复查"))) {
                continue;
            }
            String orderType = segment.contains("长期") ? "LONG" : segment.contains("备用") ? "PRN" : "STAT";
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("itemName", segmentItemName(segment));
            parameters.put("orderType", orderType);
            parameters.put("itemType", segment.contains("检查") || segment.contains("复查") ? "EXAM" : "DRUG");
            parameters.put("routeCode", routeOf(segment));
            parameters.put("frequencyCode", frequencyOf(segment));
            parameters.put("segment", clip(segment, 120));
            String typeLabel = "LONG".equals(orderType) ? "长期" : "PRN".equals(orderType) ? "备用" : "临时";
            actions.add(action(index++, "CREATE_ORDER_DRAFT",
                    "开立" + typeLabel + "医嘱：" + parameters.get("itemName"), segment, parameters));
        }
        if (utterance.contains("入院记录") || utterance.contains("起草病历") || utterance.contains("病历")) {
            actions.add(action(index++, "GENERATE_EMR", "起草病历", utterance, Map.of("recordType", "ADMISSION")));
        }
        if (utterance.contains("出院")) {
            actions.add(action(index++, "PREPARE_DISCHARGE", "准备出院", utterance, Map.of("discharge", true)));
        }
        if (utterance.contains("查询")) {
            actions.add(action(index, "QUERY", "查询", utterance, Map.of("query", clip(utterance, 80))));
        }
        if (actions.isEmpty()) {
            actions.add(action(1, "QUERY", "未能识别的临床意图", utterance, Map.of("query", clip(utterance, 80))));
        }
        return actions;
    }

    private static IntentAction action(int index, String type, String label, String utterance, Map<String, ?> parameters) {
        Map<String, Object> copied = new LinkedHashMap<>();
        parameters.forEach(copied::put);
        return new IntentAction(
                "act-" + index + "-" + type,
                type,
                label,
                0.86d,
                !"QUERY".equals(type),
                List.of(clip(utterance, 80)),
                copied
        );
    }

    static List<String> splitSegments(String utterance) {
        List<String> segments = new ArrayList<>();
        for (String part : utterance.split("[。；;\\n]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                segments.add(trimmed);
            }
        }
        return segments.isEmpty() ? List.of(utterance) : segments;
    }

    private static String segmentItemName(String segment) {
        String name = drugName(segment);
        if (!"未命名医嘱项".equals(name)) {
            return name;
        }
        String cleaned = segment.replaceAll("^(请|麻烦)?(开立|给予|加用|使用)", "")
                .replaceAll("(静脉滴注|静脉注射|静滴|静推|口服|肌注|皮下注射|雾化吸入).*$", "")
                .replaceAll("(每日一次|每日两次|每日三次|每8小时|每12小时).*$", "")
                .replaceAll("(长期|临时|备用)?医嘱.*$", "")
                .replaceAll("[，,].*$", "")
                .trim();
        return cleaned.isEmpty() ? "未命名医嘱项" : clip(cleaned, 60);
    }

    private static String routeOf(String segment) {
        if (segment.contains("口服")) return "PO";
        if (segment.contains("静脉滴注") || segment.contains("静滴")) return "IV";
        if (segment.contains("静脉注射") || segment.contains("静推")) return "IVP";
        if (segment.contains("肌注")) return "IM";
        if (segment.contains("皮下")) return "SC";
        if (segment.contains("雾化")) return "INH";
        return "";
    }

    private static String frequencyOf(String segment) {
        String upper = segment.toUpperCase(Locale.ROOT);
        if (upper.contains("BID") || segment.contains("每日两次")) return "BID";
        if (upper.contains("TID") || segment.contains("每日三次")) return "TID";
        if (upper.contains("Q8H") || segment.contains("每8小时")) return "Q8H";
        if (upper.contains("Q12H") || segment.contains("每12小时")) return "Q12H";
        if (upper.contains("QD") || segment.contains("每日一次")) return "QD";
        return "";
    }

    private static String drugName(String utterance) {
        Matcher matcher = DRUG.matcher(utterance);
        if (matcher.find()) {
            String name = matcher.group(1).replaceAll("[与和并].*$", "").trim();
            if (!name.isEmpty()) {
                return clip(name.replaceAll("(静脉滴注|静脉注射|静滴|静推|口服|肌注|皮下注射|雾化吸入).*$", "").replaceAll("(每日一次|每日两次|每日三次|每8小时|每12小时).*$", "").trim(), 255);
            }
        }
        return "未命名医嘱项";
    }

    private List<IntentAction> readActions(String parsed) {
        JsonNode node = ConfigJson.read(writes.objectMapper, parsed);
        JsonNode actions = node == null ? null : node.get("actions");
        if (actions == null || !actions.isArray()) {
            return List.of();
        }
        return writes.objectMapper.convertValue(actions, new TypeReference<List<IntentAction>>() {
        });
    }

    private IntentResult toResult(DoctorIntentEntity row) {
        return new IntentResult(
                EmrIds.text(row.getId()),
                EmrIds.text(row.getEncounterId()),
                row.getStatus(),
                readActions(row.getParsedJson()),
                row.getExpiresAt() == null ? null : row.getExpiresAt().atOffset(ZoneOffset.UTC),
                row.getCreatedAt() == null ? OffsetDateTime.now(ZoneOffset.UTC) : row.getCreatedAt().atOffset(ZoneOffset.UTC)
        );
    }

    private void assertScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardMapper.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertCanRead(actor, encounter.getAdmittingDepartmentId(), encounter.getWardId(), wardCode);
    }

    private long doctorId(AuthenticatedActor actor, Long departmentId) {
        try {
            StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(actor.userId());
            if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) {
                throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
            }
            staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
            return EmrIds.parse(identity.doctorId(), "医生编号");
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    private InpatientEncounterEntity requireOpen(long id) {
        InpatientEncounterEntity encounter = requireEncounter(id);
        if (!OPEN.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("当前住院状态不能解析意图");
        }
        return encounter;
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private DoctorIntentEntity requireIntent(long id) {
        DoctorIntentEntity row = intentMapper.selectById(id);
        if (row == null) {
            throw new DomainExceptions.ResourceNotFoundException("医生意图不存在");
        }
        return row;
    }

    private DoctorIntentEntity lockIntent(long id) {
        List<DoctorIntentEntity> rows = intentMapper.selectList(new LambdaQueryWrapper<DoctorIntentEntity>()
                .eq(DoctorIntentEntity::getId, id)
                .last("FOR UPDATE"));
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("医生意图不存在");
        }
        return rows.get(0);
    }

    private static AuthenticatedActor doctor() {
        return ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
    }

    private static String primaryType(List<IntentAction> actions) {
        if (actions.stream().anyMatch(action -> "CREATE_ORDER_DRAFT".equals(action.type()))) {
            return "ORDER";
        }
        if (actions.stream().anyMatch(action -> "APPLY_PATHWAY".equals(action.type()))) {
            return "PATHWAY";
        }
        if (actions.stream().anyMatch(action -> "GENERATE_EMR".equals(action.type()))) {
            return "EMR";
        }
        if (actions.stream().anyMatch(action -> "PREPARE_DISCHARGE".equals(action.type()))) {
            return "DISCHARGE";
        }
        return "QUERY";
    }

    private static String summary(String type) {
        return switch (type) {
            case "GENERATE_EMR" -> "仅保留病历起草草案，未直接写入签名病历";
            case "PREPARE_DISCHARGE" -> "仅保留出院准备草案，未办理出院";
            default -> "仅返回查询摘要，未改写业务数据";
        };
    }

    private static String itemCode(String name) {
        String code = "AI-" + Integer.toUnsignedString(name.hashCode(), 36).toUpperCase(Locale.ROOT);
        return code.length() <= 64 ? code : code.substring(0, 64);
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    private record Expired(boolean expired, IntentResult result) {
    }
}
