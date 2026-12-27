package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.ai.AiModels.ConfirmIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.IntentAction;
import com.carelink.inpatient.application.ai.AiModels.IntentResult;
import com.carelink.inpatient.application.ai.AiModels.ParseIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.ReasonRequest;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.application.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.application.port.AiPort.InpatientAiScene;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.application.port.StaffPort;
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
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PathwayItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientPathwayItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientPathwayMapper;
import com.carelink.inpatient.application.port.WardRepository;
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

@Service
public class DoctorIntentService {

    private static final Set<String> OPEN = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");
    private static final Set<String> ACTION_TYPES = Set.of(
            "APPLY_PATHWAY", "CREATE_ORDER_DRAFT", "GENERATE_EMR", "PREPARE_DISCHARGE", "QUERY");

    private final DoctorIntentMapper intentMapper;
    private final InpatientEncounterRepository encounterRepository;
    private final WardRepository wardRepository;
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
            InpatientEncounterRepository encounterRepository,
            WardRepository wardRepository,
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
        this.encounterRepository = encounterRepository;
        this.wardRepository = wardRepository;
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
        long encounterIdValue = ClinicalIds.parseId(encounterId, "住院编号");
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
            input.put("encounterId", ClinicalIds.text(encounter.getId()));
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
        DoctorIntentEntity row = requireIntent(ClinicalIds.parseId(intentId, "意图编号"));
        assertScope(actor, requireEncounter(row.getEncounterId()));
        return toResult(row);
    }

    public IntentResult confirm(String intentId, String idempotencyKey, ConfirmIntentRequest command) {
        AuthenticatedActor actor = doctor();
        if (command == null || command.selectedActionIds() == null || command.selectedActionIds().isEmpty()) {
            throw new DomainExceptions.ValidationException("必须勾选至少一个动作");
        }
        long id = ClinicalIds.parseId(intentId, "意图编号");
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
        long id = ClinicalIds.parseId(intentId, "意图编号");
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
                    row.setUpdatedBy(ClinicalIds.actorId(actor));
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
                row.setUpdatedBy(ClinicalIds.actorId(actor));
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
        assertNoZeroPricedDuplicateDrafts(selected);
        assertNoExistingUnconfirmedDuplicateDrafts(encounter, selected);
        ObjectNode result = writes.objectMapper.createObjectNode();
        var executed = result.putArray("executed");
        Long pathwayId = null;
        for (IntentAction action : selected) {
            switch (action.type()) {
                case "CREATE_ORDER_DRAFT" -> {
                    long orderId = insertDraftOrder(actor, doctorId, encounter, row, action);
                    executed.addObject().put("type", action.type()).put("orderId", ClinicalIds.text(orderId)).put("status", "DRAFT");
                }
                case "APPLY_PATHWAY" -> {
                    pathwayId = insertPathway(actor, doctorId, encounter, row);
                    executed.addObject().put("type", action.type()).put("patientPathwayId", ClinicalIds.text(pathwayId));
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
        row.setUpdatedBy(ClinicalIds.actorId(actor));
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
        // 落草稿前再剥一次途径前缀（overrides 可能带回「口服阿司匹林」），保证名称与目录价一致。
        String rawItemName = String.valueOf(action.parameters().getOrDefault("itemName", "未命名医嘱项"));
        String strippedItemName = OrderDraftTextParser.stripActionPrefixes(rawItemName);
        String itemName = strippedItemName.isBlank() ? rawItemName : strippedItemName;
        String orderType = String.valueOf(action.parameters().getOrDefault("orderType", "STAT"));
        InpatientOrderEntity order = new InpatientOrderEntity();
        order.setVersion(0);
        order.setOrderNo("YZ" + IdWorker.getIdStr());
        order.setEncounterId(encounter.getId());
        order.setDoctorId(doctorId);
        order.setOrderType(orderType);
        order.setStatus("DRAFT");
        order.setSource("AI_SUGGESTED");
        order.setRelatedIntentId(intent.getId());
        order.setStartTime(writes.now());
        order.setDebtBypassFlag(0);
        order.setIsVerbal(0);
        order.setCreatedBy(ClinicalIds.actorId(actor));
        order.setUpdatedBy(ClinicalIds.actorId(actor));
        AiWrites.insert(() -> orderMapper.insert(order), "医嘱号已存在");
        OrderItemEntity item = new OrderItemEntity();
        item.setVersion(0);
        item.setOrderId(order.getId());
        item.setItemType(String.valueOf(action.parameters().getOrDefault("itemType", "DRUG")));
        // Phase 5 修复：草稿按价格目录回填单价/单位/编码，手动改价（overrides）优先；
        // 匹配不到保留 0，前端草稿卡已提示未匹配价格。校对计费按回填价生成，不再全 ¥0。
        OrderItemPriceCatalog.Entry catalog = OrderItemPriceCatalog.match(itemName);
        String catalogCode = textParam(action.parameters().get("itemCode"));
        item.setItemCode(!catalogCode.isBlank() ? clip(catalogCode, 64)
                : catalog != null ? catalog.itemCode() : itemCode(itemName));
        item.setItemName(clip(itemName, 255));
        item.setQuantity(BigDecimal.ONE);
        BigDecimal manualPrice = priceParam(action.parameters().get("unitPrice"));
        item.setUnitPrice(manualPrice != null ? manualPrice
                : catalog != null ? catalog.unitPrice() : BigDecimal.ZERO);
        String unit = textParam(action.parameters().get("unit"));
        item.setUnit(!unit.isBlank() ? clip(unit, 16) : catalog != null ? catalog.unit() : null);
        String route = normalizeRoute(String.valueOf(action.parameters().getOrDefault("routeCode", "")));
        if (route.isBlank()) route = OrderDraftTextParser.routeCodeOf(rawItemName);
        if (!route.isBlank()) item.setRouteCode(route);
        // Phase 5：频次/疗程只进草稿字段，医生确认后走现有提交校对拆解；非法值剔除不落库。
        String freq = OrderDraftTextParser.validFrequency(action.parameters().get("frequencyCode"));
        if (!freq.isBlank()) item.setFrequencyCode(freq);
        Integer durationDays = OrderDraftTextParser.validDurationDays(action.parameters().get("durationDays"));
        if (durationDays != null) item.setDurationDays(durationDays);
        item.setStatus("ACTIVE");
        item.setHighRisk(0);
        item.setSkinTestRequired(0);
        item.setCreatedBy(ClinicalIds.actorId(actor));
        item.setUpdatedBy(ClinicalIds.actorId(actor));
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
        patientPathway.setCreatedBy(ClinicalIds.actorId(actor));
        patientPathway.setUpdatedBy(ClinicalIds.actorId(actor));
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
            item.setCreatedBy(ClinicalIds.actorId(actor));
            item.setUpdatedBy(ClinicalIds.actorId(actor));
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
        row.setModelName(AiModelNames.normalize(modelName));
        row.setPromptVersion("1");
        row.setExpiresAt(writes.now().plusMinutes(30));
        row.setCreatedBy(ClinicalIds.actorId(actor));
        row.setUpdatedBy(ClinicalIds.actorId(actor));
        AiWrites.insert(() -> intentMapper.insert(row), "医生意图已存在");
        return toResult(row);
    }

    private List<String> secrets(InpatientEncounterEntity encounter, long doctorId) {
        List<String> secrets = new ArrayList<>();
        PatientAccessContext access = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(encounter.getId()), null);
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(ClinicalIds.text(encounter.getPatientId()), access);
        if (patient != null && patient.patientName() != null) {
            secrets.add(patient.patientName());
        }
        StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(doctorId), ClinicalIds.text(encounter.getAdmittingDepartmentId()));
        if (doctor.doctorName() != null) {
            secrets.add(doctor.doctorName());
        }
        if (doctor.employeeNo() != null) {
            secrets.add(doctor.employeeNo());
        }
        return secrets;
    }

    private static String resolveModelName(AiStructuredResponse ai) {
        return AiModelNames.normalize(ai == null ? null : ai.modelVersion());
    }

    private List<IntentAction> mergeActions(List<IntentAction> rules, AiStructuredResponse ai, List<String> secrets) {
        List<IntentAction> merged = new ArrayList<>(rules);
        JsonNode output = ai == null ? null : ai.output();
        if (output == null || !output.path("actions").isArray()) {
            return dedupeOrderDrafts(merged);
        }
        int index = merged.size() + 1;
        for (JsonNode node : output.path("actions")) {
            String type = node.path("type").asText("");
            String aiItem = node.path("parameters").path("itemName").asText("");
            // 医嘱草稿不在此按原名精确去重：规则与 AI 命名常不一致（「阿司匹林」vs
            // 「口服阿司匹林」/「阿司匹林肠溶片」），统一交给 dedupeOrderDrafts 按
            // 规范化名称/目录编码合并；非医嘱动作仍按类型+项目名精确去重。
            if (!ACTION_TYPES.contains(type) || (!"CREATE_ORDER_DRAFT".equals(type)
                    && merged.stream().anyMatch(action -> type.equals(action.type())
                    && aiItem.equals(String.valueOf(action.parameters().getOrDefault("itemName", "")))))) {
                continue;
            }
            String label = EmrRedactor.redact(node.path("label").asText(type), secrets);
            Map<String, Object> parameters = new LinkedHashMap<>();
            if (node.path("parameters").isObject()) {
                node.path("parameters").fields().forEachRemaining(entry ->
                        parameters.put(entry.getKey(), EmrRedactor.redact(entry.getValue().asText(""), secrets)));
            }
            if ("CREATE_ORDER_DRAFT".equals(type)) {
                enrichPrice(parameters);
            }
            merged.add(action(index++, type, label.isBlank() ? type : label, label, parameters));
        }
        return dedupeOrderDrafts(merged);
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
            if (!OrderDraftTextParser.looksLikeOrder(segment)) {
                continue;
            }
            OrderDraftTextParser.ParsedDraft draft = OrderDraftTextParser.parse(segment);
            String orderType = draft.orderType();
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("itemName", draft.itemName());
            parameters.put("orderType", orderType);
            parameters.put("itemType", draft.itemType());
            parameters.put("routeCode", draft.routeCode());
            parameters.put("frequencyCode", draft.frequencyCode());
            if (draft.durationDays() != null) {
                parameters.put("durationDays", draft.durationDays());
            }
            parameters.put("segment", clip(segment, 120));
            enrichPrice(parameters);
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
                ClinicalIds.text(row.getId()),
                ClinicalIds.text(row.getEncounterId()),
                row.getStatus(),
                readActions(row.getParsedJson()),
                row.getExpiresAt() == null ? null : row.getExpiresAt().atOffset(ZoneOffset.UTC),
                row.getCreatedAt() == null ? OffsetDateTime.now(ZoneOffset.UTC) : row.getCreatedAt().atOffset(ZoneOffset.UTC)
        );
    }

    private void assertScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardRepository.selectById(encounter.getWardId());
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
            return ClinicalIds.parseId(identity.doctorId(), "医生编号");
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
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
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

    /**
     * 确认门禁：勾选草稿中存在同项目重复且含零价条目时拒绝确认落草稿，
     * 避免零价重复草稿（如旧解析「复查尿常规」¥0 +「尿常规」有价）双双落库后重复校对计费。
     * 解析阶段已去重合并，此处兜底存量意图与 overrides 改名/改价造成的重复。
     */
    public static void assertNoZeroPricedDuplicateDrafts(List<IntentAction> selected) {
        List<IntentAction> drafts = new ArrayList<>();
        List<BigDecimal> originalPrices = new ArrayList<>();
        for (IntentAction action : selected) {
            if (!"CREATE_ORDER_DRAFT".equals(action.type())) {
                continue;
            }
            Map<String, Object> parameters = new LinkedHashMap<>(
                    action.parameters() == null ? Map.of() : action.parameters());
            // 零价判定看回填前原价：存量意图「复查尿常规」¥0 若先回填目录价会掩盖重复零价。
            originalPrices.add(priceParam(parameters.get("unitPrice")));
            enrichPrice(parameters);
            drafts.add(new IntentAction(action.actionId(), action.type(), action.label(),
                    action.confidence(), action.requiresConfirmation(), action.evidence(), parameters));
        }
        for (int i = 0; i < drafts.size(); i++) {
            for (int j = i + 1; j < drafts.size(); j++) {
                if (!isSameOrderDraft(drafts.get(i), drafts.get(j))) {
                    continue;
                }
                BigDecimal left = originalPrices.get(i);
                BigDecimal right = originalPrices.get(j);
                if (left == null || left.signum() <= 0 || right == null || right.signum() <= 0) {
                    throw new DomainExceptions.ValidationException(
                            "含零价重复草稿（" + textParam(drafts.get(j).parameters().get("itemName"))
                                    + "），请取消勾选零价重复项后再确认，避免重复计费");
                }
            }
        }
    }

    /**
     * 确认前查重：同 encounter 已有未确认（DRAFT）草稿与本次勾选草稿同药品+
     * 频次+途径（去重键同 {@link #isSameOrderDraft}）时拒绝确认，避免重复解析/
     * 重复确认落两条相同草稿后重复校对计费。医生先处理已有草稿（提交校对或
     * 删除）或取消勾选本次重复项后再确认；不同频次/途径/剂量不拦截。
     */
    private void assertNoExistingUnconfirmedDuplicateDrafts(
            InpatientEncounterEntity encounter, List<IntentAction> selected) {
        List<IntentAction> drafts = new ArrayList<>();
        for (IntentAction action : selected) {
            if (!"CREATE_ORDER_DRAFT".equals(action.type())) {
                continue;
            }
            Map<String, Object> parameters = new LinkedHashMap<>(
                    action.parameters() == null ? Map.of() : action.parameters());
            enrichPrice(parameters);
            drafts.add(new IntentAction(action.actionId(), action.type(), action.label(),
                    action.confidence(), action.requiresConfirmation(), action.evidence(), parameters));
        }
        if (drafts.isEmpty()) {
            return;
        }
        List<InpatientOrderEntity> existingOrders = orderMapper.selectList(
                new LambdaQueryWrapper<InpatientOrderEntity>()
                        .eq(InpatientOrderEntity::getEncounterId, encounter.getId())
                        .eq(InpatientOrderEntity::getStatus, "DRAFT"));
        if (existingOrders == null || existingOrders.isEmpty()) {
            return;
        }
        List<Long> orderIds = existingOrders.stream().map(InpatientOrderEntity::getId).toList();
        List<OrderItemEntity> existingItems = orderItemMapper.selectList(
                new LambdaQueryWrapper<OrderItemEntity>()
                        .in(OrderItemEntity::getOrderId, orderIds)
                        .eq(OrderItemEntity::getStatus, "ACTIVE"));
        if (existingItems == null || existingItems.isEmpty()) {
            return;
        }
        for (OrderItemEntity item : existingItems) {
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("itemName", item.getItemName());
            parameters.put("itemCode", item.getItemCode());
            parameters.put("itemType", item.getItemType());
            parameters.put("routeCode", item.getRouteCode());
            parameters.put("frequencyCode", item.getFrequencyCode());
            parameters.put("dosage", item.getDosage());
            parameters.put("specification", item.getSpecification());
            parameters.put("quantity", item.getQuantity());
            enrichPrice(parameters);
            IntentAction existing = new IntentAction(
                    "existing-" + item.getId(), "CREATE_ORDER_DRAFT", "已有未确认草稿",
                    1.0, true, List.of(), parameters);
            for (IntentAction draft : drafts) {
                if (isSameOrderDraft(existing, draft)) {
                    throw new DomainExceptions.ValidationException(
                            "该患者已有未确认的相同医嘱草稿（"
                                    + textParam(draft.parameters().get("itemName"))
                                    + (normalizedFrequency(draft.parameters()).isBlank()
                                            ? "" : " " + normalizedFrequency(draft.parameters()))
                                    + "），请先提交校对或删除已有草稿，或取消勾选本次重复项后再确认，避免重复开嘱计费");
                }
            }
        }
    }

    /**
     * 批量医嘱草稿去重合并（规则解析 + 真实模型重复拆分的兜底）。
     *
     * <p>判定规则：两条 CREATE_ORDER_DRAFT 同时满足以下两条才算同一条医嘱、合并为一：
     * <ol>
     *   <li>身份相同：目录/参数 itemCode 相同，或规范化项目名相同
     *       （剥途径前缀/后缀、去剂量尾巴与空白标点，如「口服阿司匹林」「阿司匹林肠溶片」
     *       经目录编码 XY-ASP102 判同，「阿司匹林100mg」「阿司匹林」经规范化名判同）；</li>
     *   <li>区分字段无冲突：频次、剂量（dosage/dose/specification 参数或名称内嵌规格）、
     *       数量、途径、项目类型——双方都有值且不同即确属两条（如阿司匹林 QD 与 BID、
     *       100mg 与 50mg、静推与肌注），不合并；一方缺失则合并并补齐。</li>
     * </ol>
     * orderType/疗程不作区分字段：规则解析常把「每日一次」判临时、AI 判长期，属同一条
     * 的口径差异，合并时长期优先、疗程取有值一方。合并保留有价/信息更全的一条
     * （目录价优先，其次频次/疗程/途径/编码等完整度），零价重复条目被丢弃，
     * 其独有字段（频次/疗程/途径等）补入保留条目，证据片段取并集。
     * 非医嘱动作原样保留、顺序不变；合并结果占首次出现的位置。
     */
    public static List<IntentAction> dedupeOrderDrafts(List<IntentAction> actions) {
        List<IntentAction> result = new ArrayList<>();
        for (IntentAction action : actions) {
            if (!"CREATE_ORDER_DRAFT".equals(action.type())) {
                result.add(action);
                continue;
            }
            // 拷贝参数再回填价格/剥途径前缀，不改调用方传入的 Map。
            Map<String, Object> parameters = new LinkedHashMap<>(
                    action.parameters() == null ? Map.of() : action.parameters());
            enrichPrice(parameters);
            IntentAction draft = new IntentAction(action.actionId(), action.type(), action.label(),
                    action.confidence(), action.requiresConfirmation(), action.evidence(), parameters);
            int existingIndex = -1;
            for (int i = 0; i < result.size(); i++) {
                if ("CREATE_ORDER_DRAFT".equals(result.get(i).type())
                        && isSameOrderDraft(result.get(i), draft)) {
                    existingIndex = i;
                    break;
                }
            }
            if (existingIndex < 0) {
                result.add(draft);
            } else {
                result.set(existingIndex, mergeDrafts(result.get(existingIndex), draft));
            }
        }
        return result;
    }

    private static boolean isSameOrderDraft(IntentAction left, IntentAction right) {
        if (!sameDraftIdentity(left.parameters(), right.parameters())) {
            return false;
        }
        return !conflicts(normalizedFrequency(left.parameters()), normalizedFrequency(right.parameters()))
                && !conflicts(dosageOf(left.parameters()), dosageOf(right.parameters()))
                && !conflicts(quantityOf(left.parameters()), quantityOf(right.parameters()))
                && !conflicts(normalizeRoute(textParam(left.parameters().get("routeCode"))),
                        normalizeRoute(textParam(right.parameters().get("routeCode"))))
                && !conflicts(textParam(left.parameters().get("itemType")).toUpperCase(Locale.ROOT),
                        textParam(right.parameters().get("itemType")).toUpperCase(Locale.ROOT));
    }

    private static boolean sameDraftIdentity(Map<String, Object> left, Map<String, Object> right) {
        String leftCode = identityCode(left);
        String rightCode = identityCode(right);
        if (!leftCode.isBlank() && leftCode.equalsIgnoreCase(rightCode)) {
            return true;
        }
        String leftName = OrderDraftTextParser.normalizeItemName(textParam(left.get("itemName")));
        String rightName = OrderDraftTextParser.normalizeItemName(textParam(right.get("itemName")));
        return !leftName.isEmpty() && leftName.equals(rightName);
    }

    /** 身份编码：目录匹配编码优先（enrichPrice 已回填），其次 AI/参数自带编码。 */
    private static String identityCode(Map<String, Object> parameters) {
        OrderItemPriceCatalog.Entry catalog =
                OrderItemPriceCatalog.match(textParam(parameters.get("itemName")));
        return catalog != null ? catalog.itemCode() : textParam(parameters.get("itemCode"));
    }

    private static boolean conflicts(String left, String right) {
        return !left.isBlank() && !right.isBlank() && !left.equals(right);
    }

    private static String normalizedFrequency(Map<String, Object> parameters) {
        String frequency = OrderDraftTextParser.validFrequency(parameters.get("frequencyCode"));
        return "DAILY".equals(frequency) ? "QD" : frequency;
    }

    private static String dosageOf(Map<String, Object> parameters) {
        for (String key : List.of("dosage", "dose", "specification", "spec")) {
            String value = textParam(parameters.get(key))
                    .replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (!value.isBlank()) {
                return value;
            }
        }
        return OrderDraftTextParser.dosageSignature(textParam(parameters.get("itemName")));
    }

    private static String quantityOf(Map<String, Object> parameters) {
        String value = textParam(parameters.get("quantity"));
        if (value.isBlank()) {
            return "";
        }
        try {
            return new BigDecimal(value).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException ex) {
            return value.toLowerCase(Locale.ROOT);
        }
    }

    /** 合并两条重复草稿：有价/信息更全者胜出，败者独有字段补入胜者。 */
    private static IntentAction mergeDrafts(IntentAction left, IntentAction right) {
        boolean rightWins = draftScore(right.parameters()) > draftScore(left.parameters());
        IntentAction winner = rightWins ? right : left;
        IntentAction loser = rightWins ? left : right;
        Map<String, Object> parameters = new LinkedHashMap<>(winner.parameters());
        for (String key : List.of("frequencyCode", "durationDays", "routeCode", "itemCode",
                "unit", "unitPrice", "priceMatched", "dosage", "segment", "itemType", "orderType")) {
            if (isBlankValue(parameters.get(key)) && !isBlankValue(loser.parameters().get(key))) {
                parameters.put(key, loser.parameters().get(key));
            }
        }
        // 长期口径比规则默认的临时更具体；备用（PRN）不被长期覆盖。
        if ("LONG".equals(textParam(loser.parameters().get("orderType")))
                && "STAT".equals(textParam(parameters.get("orderType")))) {
            parameters.put("orderType", "LONG");
        }
        String itemName = OrderDraftTextParser.stripActionPrefixes(textParam(parameters.get("itemName")));
        if (!itemName.isBlank()) {
            parameters.put("itemName", itemName);
        }
        enrichPrice(parameters);
        LinkedHashSet<String> evidence = new LinkedHashSet<>();
        if (winner.evidence() != null) evidence.addAll(winner.evidence());
        if (loser.evidence() != null) evidence.addAll(loser.evidence());
        String orderType = textParam(parameters.get("orderType"));
        String typeLabel = "LONG".equals(orderType) ? "长期" : "PRN".equals(orderType) ? "备用" : "临时";
        return new IntentAction(winner.actionId(), winner.type(),
                "开立" + typeLabel + "医嘱：" + textParam(parameters.get("itemName")),
                Math.max(winner.confidence(), loser.confidence()),
                winner.requiresConfirmation() || loser.requiresConfirmation(),
                List.copyOf(evidence), parameters);
    }

    /** 完整度评分：有价最重要，其次频次/疗程/途径/编码/剂量等字段齐全程度。 */
    private static int draftScore(Map<String, Object> parameters) {
        int score = 0;
        BigDecimal price = priceParam(parameters.get("unitPrice"));
        if (price != null && price.signum() > 0) score += 100;
        if (Boolean.TRUE.equals(parameters.get("priceMatched"))) score += 10;
        if (!normalizedFrequency(parameters).isBlank()) score += 5;
        if (OrderDraftTextParser.validDurationDays(parameters.get("durationDays")) != null) score += 5;
        if (!textParam(parameters.get("routeCode")).isBlank()) score += 3;
        if (!textParam(parameters.get("itemCode")).isBlank()) score += 3;
        if (!dosageOf(parameters).isBlank()) score += 3;
        if (!textParam(parameters.get("unit")).isBlank()) score += 2;
        if ("LONG".equals(textParam(parameters.get("orderType")))) score += 2;
        if (!textParam(parameters.get("segment")).isBlank()) score += 1;
        return score;
    }

    private static boolean isBlankValue(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) {
            return true;
        }
        if (value instanceof Number number) {
            return number.doubleValue() == 0d;
        }
        return String.valueOf(value).isBlank() || "0".equals(String.valueOf(value).trim());
    }

    /**
     * 草稿参数回填目录价：匹配到带 unitPrice/unit/itemCode/priceMatched=true，否则 priceMatched=false。
     * 项目名先剥途径前缀（AI 偶把「口服阿司匹林」整名返回），途径字段优先取原名途径词、
     * 其次已有 routeCode、最后目录默认途径，保证剥名后 routeCode 仍正确填充。
     */
    private static void enrichPrice(Map<String, Object> parameters) {
        String rawName = String.valueOf(parameters.getOrDefault("itemName", ""));
        String itemName = OrderDraftTextParser.stripActionPrefixes(rawName);
        if (!itemName.isBlank()) {
            parameters.put("itemName", itemName);
        }
        String route = textParam(parameters.get("routeCode"));
        if (route.isBlank()) {
            route = OrderDraftTextParser.routeCodeOf(rawName);
        }
        OrderItemPriceCatalog.Entry catalog = OrderItemPriceCatalog.match(itemName);
        if (catalog == null) {
            // 目录未匹配但已有手动/AI 单价时保留有价标记，避免合并后误报零价。
            BigDecimal existingPrice = priceParam(parameters.get("unitPrice"));
            parameters.put("priceMatched", existingPrice != null && existingPrice.signum() > 0);
            if (!route.isBlank()) {
                parameters.put("routeCode", normalizeRoute(route));
            }
            return;
        }
        parameters.put("priceMatched", true);
        // 目录项目类型为准：「复查尿常规」规则判 EXAM、目录为 LAB，不对齐会让去重因类型冲突判异。
        parameters.put("itemType", catalog.itemType());
        parameters.put("unitPrice", catalog.unitPrice());
        parameters.put("unit", catalog.unit());
        parameters.put("itemCode", catalog.itemCode());
        parameters.put("routeCode", route.isBlank() ? catalog.routeCode() : normalizeRoute(route));
    }

    /** 输液/静滴统一静脉滴注 IVGTT；AI 旧口径 IV 归一化，避免误标静脉注射。 */
    private static String normalizeRoute(String route) {
        String trimmed = route == null ? "" : route.trim().toUpperCase(Locale.ROOT);
        return "IV".equals(trimmed) ? "IVGTT" : trimmed;
    }

    private static String textParam(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    /** 手动单价解析：非负数才采纳，非法/负数返回 null 走目录价。 */
    private static BigDecimal priceParam(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) {
            return null;
        }
        try {
            BigDecimal price = new BigDecimal(String.valueOf(raw).trim());
            return price.signum() >= 0 ? price : null;
        } catch (NumberFormatException ex) {
            return null;
        }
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
