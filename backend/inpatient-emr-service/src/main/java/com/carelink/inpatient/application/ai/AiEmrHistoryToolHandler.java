package com.carelink.inpatient.application.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.carelink.inpatient.application.ai.AiToolAuditSupport.RedactedBody;
import com.carelink.inpatient.application.ai.RagRanking.GuidelineHit;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.EmrModels.ValidationIssue;
import com.carelink.inpatient.application.emr.EmrRecordOrdering;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.emr.EmrValidation;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.*;
import com.carelink.inpatient.application.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.application.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.*;
import com.carelink.inpatient.infrastructure.persistence.mapper.*;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;

@Component
public class AiEmrHistoryToolHandler {
    private static final Logger log = LoggerFactory.getLogger(AiEmrHistoryToolHandler.class);
    private final AiToolAuditSupport auditSupport;
    private final PatientPort patientPort;
    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final InpatientEncounterRepository encounterRepository;
    private final EmrRecordRepository emrRecordRepository;
    private final EmrRecordVersionMapper versionMapper;
    private final ConsultationRecordMapper consultationMapper;
    private final EmrTemplateMapper templateMapper;
    private final EmrConflictMapper conflictMapper;
    private final RagKnowledgeService ragKnowledgeService;
    private final PharmacyPort pharmacyPort;
    private final AiPort aiPort;
    private final AiWrites writes;
    private final Clock clock;
    public AiEmrHistoryToolHandler(
            AiToolAuditSupport auditSupport,
            PatientPort patientPort,
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            InpatientEncounterRepository encounterRepository,
            EmrRecordRepository emrRecordRepository,
            EmrRecordVersionMapper versionMapper,
            ConsultationRecordMapper consultationMapper,
            EmrTemplateMapper templateMapper,
            EmrConflictMapper conflictMapper,
            RagKnowledgeService ragKnowledgeService,
            PharmacyPort pharmacyPort,
            AiPort aiPort,
            AiWrites writes,
            Clock clock
    ) {
        this.auditSupport = auditSupport;
        this.patientPort = patientPort;
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.encounterRepository = encounterRepository;
        this.emrRecordRepository = emrRecordRepository;
        this.versionMapper = versionMapper;
        this.consultationMapper = consultationMapper;
        this.templateMapper = templateMapper;
        this.conflictMapper = conflictMapper;
        this.ragKnowledgeService = ragKnowledgeService;
        this.pharmacyPort = pharmacyPort;
        this.aiPort = aiPort;
        this.writes = writes;
        this.clock = clock;
    }
    public RedactedBody emrHistory(AuthenticatedActor actor, Map<String, Object> args) {
        String patientText = AiToolAuditSupport.text(args.get("patientId"));
        String encounterText = AiToolAuditSupport.text(args.get("encounterId"));
        String registrationText = AiToolAuditSupport.text(args.get("registrationId"));
        boolean patientBlank = patientText == null || patientText.isBlank();
        boolean encounterBlank = encounterText == null || encounterText.isBlank();
        boolean registrationBlank = registrationText == null || registrationText.isBlank();
        if (actor.isOutpatientWorkstation() && !encounterBlank) {
            throw new DomainExceptions.AccessDeniedForResourceException("门诊工作站禁止传入 encounterId");
        }
        if (actor.isOutpatientWorkstation() && registrationBlank) {
            throw new DomainExceptions.AccessDeniedForResourceException("门诊工作站必须提供有效挂号单号");
        }
        if (actor.isInpatientWorkstation() && !registrationBlank) {
            throw new DomainExceptions.AccessDeniedForResourceException("住院工作站禁止传入 registrationId");
        }
        if (patientBlank && encounterBlank && registrationBlank) {
            throw new DomainExceptions.ValidationException("patientId、encounterId 或 registrationId 至少提供一项");
        }
        long patientId;
        List<String> secrets = new ArrayList<>();
        PatientAccessContext accessContext;
        if (!encounterBlank) {
            InpatientEncounterEntity encounter = auditSupport.scoped(actor, ClinicalIds.parseId(encounterText, "住院编号"));
            if (encounter.getPatientId() == null) {
                throw new DomainExceptions.StateConflictException("住院记录缺少患者");
            }
            if (!patientBlank && !patientText.equals(ClinicalIds.text(encounter.getPatientId()))) {
                throw new DomainExceptions.AccessDeniedForResourceException("患者与住院记录不匹配");
            }
            patientId = encounter.getPatientId();
            secrets.addAll(auditSupport.encounterSecrets(encounter.getId()));
            accessContext = new PatientAccessContext(
                    PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(encounter.getId()), null);
        } else if (!registrationBlank) {
            String regId = registrationText.trim();
            OutpatientPort.RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                    regId, patientBlank ? null : patientText);
            if (summary == null) {
                throw new DomainExceptions.ResourceNotFoundException("挂号单不存在: " + regId);
            }
            if ("CANCELLED".equalsIgnoreCase(summary.status())) {
                throw new DomainExceptions.AccessDeniedForResourceException("已取消挂号单禁止访问病史");
            }
            if (!actor.hasRole(RoleCode.ADMIN) && !actor.hasRole(RoleCode.QC_OFFICER)) {
                StaffPort.DoctorBrief doctor = currentDoctor(actor);
                boolean departmentOk = false;
                try {
                    departmentOk = serves(doctor, ClinicalIds.parseId(summary.departmentId(), "科室编号"));
                } catch (RuntimeException ignored) {
                    departmentOk = false;
                }
                if (doctor == null
                        || !Objects.equals(doctor.doctorId(), summary.doctorId())
                        || !departmentOk) {
                    throw new DomainExceptions.AccessDeniedForResourceException("无权访问该挂号单的病史");
                }
            }
            String summaryPatientId = summary.patientId();
            if (summaryPatientId == null || summaryPatientId.isBlank()) {
                throw new DomainExceptions.StateConflictException("挂号单缺少患者");
            }
            if (!patientBlank && !patientText.equals(summaryPatientId)) {
                throw new DomainExceptions.AccessDeniedForResourceException("患者与挂号单不匹配");
            }
            patientId = ClinicalIds.parseId(summaryPatientId, "患者编号");
            accessContext = new PatientAccessContext(
                    PatientAccessContext.PURPOSE_OUTPATIENT, null, null, regId);
            String resolvedPatient = Long.toString(patientId);
            requireVerified(resolvedPatient, accessContext);
            secrets.addAll(patientSecrets(actor, resolvedPatient, accessContext));
        } else {
            patientId = ClinicalIds.parseId(patientText, "患者编号");
            VerifiedPatientHistory readable = verifiedPatientHistory(actor, patientId);
            accessContext = readable.context();
            secrets.addAll(readable.secrets());
        }
        List<EmrRecordEntity> records = emrRecordRepository.selectList(EmrRecordOrdering.applyOrder(
                        new QueryWrapper<EmrRecordEntity>()
                                .eq("patient_id", patientId)
                                .ne("status", "VOID"))
                .last("LIMIT 5"));
        List<Map<String, Object>> items = new ArrayList<>();
        for (EmrRecordEntity record : records) {
            String excerpt = record.getTitle() == null ? "" : record.getTitle();
            if (record.getCurrentVersionId() != null) {
                EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
                if (version != null && version.getPlainText() != null && !version.getPlainText().isBlank()) {
                    excerpt = version.getPlainText();
                }
            }
            if (excerpt.length() > 180) {
                excerpt = excerpt.substring(0, 180);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("recordId", ClinicalIds.text(record.getId()));
            item.put("recordType", record.getRecordType());
            item.put("recordDate", record.getRecordDate() == null ? null : record.getRecordDate().toString());
            item.put("recordSeq", record.getRecordSeq());
            item.put("createdAt", record.getCreatedAt() == null ? null
                    : record.getCreatedAt().atOffset(java.time.ZoneOffset.UTC).toString());
            item.put("status", record.getStatus());
            item.put("summary", EmrRedactor.redact(excerpt, secrets));
            items.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("patientId", Long.toString(patientId));
        body.put("items", items);
        if ("true".equalsIgnoreCase(AiToolAuditSupport.text(args.get("synthesizePastHistory")))) {
            synthesizePastHistory(patientId, accessContext, secrets, body);
        }
        return new RedactedBody(body, secrets);
    }
    private void synthesizePastHistory(
            long patientId,
            PatientAccessContext accessContext,
            List<String> secrets,
            Map<String, Object> body
    ) {
        List<EmrRecordEntity> records = emrRecordRepository.selectList(EmrRecordOrdering.applyOrder(
                        new QueryWrapper<EmrRecordEntity>()
                                .eq("patient_id", patientId)
                                .in("status", List.of("SIGNED", "ARCHIVED")))
                .last("LIMIT 5"));
        int total = records.size();
        List<Map<String, Object>> sources = new ArrayList<>();
        List<Map<String, Object>> aiSources = new ArrayList<>();
        for (int idx = 0; idx < total; idx++) {
            EmrRecordEntity record = records.get(idx);
            EmrRecordVersionEntity version = record.getCurrentVersionId() == null
                    ? null : versionMapper.selectById(record.getCurrentVersionId());
            int recencyRank = idx + 1;
            int visitOrder = total - idx;
            String detailTier = recencyRank == 1 ? "DETAILED" : (recencyRank <= 3 ? "SUMMARY" : "BRIEF");
            Map<String, String> sectionMap = structuredSections(version, secrets);
            String excerpt = tierHistoryExcerpt(detailTier, version, record.getTitle(), sectionMap, secrets);
            String title = EmrRedactor.redact(record.getTitle() == null ? "" : record.getTitle(), secrets);
            String recordDate = record.getRecordDate() == null ? null : record.getRecordDate().toString();
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("recordId", ClinicalIds.text(record.getId()));
            source.put("recordType", record.getRecordType());
            source.put("recordDate", recordDate);
            source.put("recordSeq", record.getRecordSeq());
            source.put("createdAt", record.getCreatedAt() == null ? null
                    : record.getCreatedAt().atOffset(java.time.ZoneOffset.UTC).toString());
            source.put("title", title);
            source.put("status", record.getStatus());
            source.put("excerpt", excerpt);
            source.put("visitOrder", visitOrder);
            source.put("recencyRank", recencyRank);
            source.put("detailTier", detailTier);
            sources.add(source);
            Map<String, Object> aiSource = new LinkedHashMap<>();
            aiSource.put("recordId", ClinicalIds.text(record.getId()));
            aiSource.put("recordType", record.getRecordType());
            aiSource.put("recordDate", recordDate);
            aiSource.put("title", title);
            aiSource.put("status", record.getStatus());
            aiSource.put("excerpt", excerpt);
            aiSource.put("visitOrder", visitOrder);
            aiSource.put("recencyRank", recencyRank);
            aiSource.put("detailTier", detailTier);
            if ("DETAILED".equals(detailTier) && !sectionMap.isEmpty()) {
                aiSource.put("sections", sectionMap);
            }
            aiSources.add(aiSource);
        }
        aiSources.sort(java.util.Comparator.comparingInt(row -> ((Number) row.get("visitOrder")).intValue()));
        List<String> historyPoints = new ArrayList<>();
        for (Map<String, Object> aiSource : aiSources) {
            String excerpt = aiSource.get("excerpt") == null ? "" : String.valueOf(aiSource.get("excerpt"));
            if (!excerpt.isBlank()) {
                historyPoints.add(excerpt);
            }
        }
        List<String> warnings = new ArrayList<>();
        List<String> confirmedFacts = new ArrayList<>();
        List<String> pendingAllergens = new ArrayList<>();
        String allergyStatus = collectAllergyFacts(
                patientId, accessContext, secrets, warnings, confirmedFacts, pendingAllergens);
        if (sources.isEmpty() && "UNKNOWN".equals(allergyStatus) && confirmedFacts.isEmpty()) {
            warnings.add("未检出已签名历史病历；过敏史尚未核实，请现场询问补充");
            body.put("suggestedPastHistory", "");
            body.put("synthesisMode", "FALLBACK_EXTRACTION");
            body.put("modelVersion", null);
            body.put("degradedReason", "未检出已签名历史病历且过敏史未核实，未生成既往史事实");
            body.put("allergyStatus", allergyStatus);
            body.put("sources", sources);
            body.put("warnings", warnings);
            return;
        }
        String suggested = "";
        String synthesisMode = "FALLBACK_EXTRACTION";
        String modelVersion = null;
        String degradedReason = null;
        boolean aiSucceeded = false;
        try {
            ObjectNode input = writes.objectMapper.createObjectNode();
            input.put("allergyStatus", allergyStatus);
            ArrayNode sourceNodes = input.putArray("sources");
            for (Map<String, Object> source : aiSources) {
                ObjectNode node = sourceNodes.addObject();
                node.put("recordId", AiToolAuditSupport.nullableText(source.get("recordId")));
                node.put("recordType", AiToolAuditSupport.nullableText(source.get("recordType")));
                node.put("recordDate", AiToolAuditSupport.nullableText(source.get("recordDate")));
                node.put("title", AiToolAuditSupport.nullableText(source.get("title")));
                node.put("status", AiToolAuditSupport.nullableText(source.get("status")));
                node.put("excerpt", AiToolAuditSupport.nullableText(source.get("excerpt")));
                node.put("visitOrder", ((Number) source.get("visitOrder")).intValue());
                node.put("recencyRank", ((Number) source.get("recencyRank")).intValue());
                node.put("detailTier", AiToolAuditSupport.nullableText(source.get("detailTier")));
                Object sectionsValue = source.get("sections");
                if (sectionsValue instanceof Map<?, ?> sectionEntries) {
                    ObjectNode sectionsNode = node.putObject("sections");
                    for (Map.Entry<?, ?> entry : sectionEntries.entrySet()) {
                        sectionsNode.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                    }
                }
            }
            ArrayNode factsNode = input.putArray("confirmedAllergyFacts");
            for (String fact : confirmedFacts) {
                factsNode.add(fact);
            }
            String traceId = TraceContext.currentTraceId();
            String requestId = traceId == null || traceId.isBlank()
                    ? "k02-past-history-" + patientId : traceId;
            AiStructuredResponse response = aiPort.structured(new AiStructuredRequest(
                    requestId, AiPort.InpatientAiScene.EMR_GENERATION, "1", input));
            String draftText = response == null || response.output() == null
                    ? "" : response.output().path("draftText").asText("");
            String aiWarnings = response == null || response.output() == null
                    ? "" : response.output().path("warnings").toString();
            if (!draftText.isBlank() && !aiWarnings.contains("STUB_NO_CLINICAL_FACT")) {
                String redactedDraft = EmrRedactor.redact(draftText.trim(), secrets);
                String safetyViolation = aiDraftSafetyViolation(
                        redactedDraft, allergyStatus, pendingAllergens);
                if (safetyViolation == null) {
                    suggested = redactedDraft;
                    synthesisMode = "AI_FUNCTION_CALLING";
                    modelVersion = AiModelNames.isDegraded(response.modelVersion())
                            ? null : AiModelNames.normalize(response.modelVersion());
                    degradedReason = null;
                    aiSucceeded = true;
                } else {
                    degradedReason = safetyViolation;
                }
            } else if (aiWarnings.contains("STUB_NO_CLINICAL_FACT")) {
                degradedReason = "AI 服务返回占位内容（STUB_NO_CLINICAL_FACT），已降级为本地规则提取";
            } else {
                degradedReason = "AI 未返回可用既往史，已降级为本地规则提取";
            }
        } catch (RuntimeException ex) {
            degradedReason = "AI 调用异常，已降级为本地规则提取";
        }
        if (!aiSucceeded) {
            LinkedHashSet<String> parts = new LinkedHashSet<>();
            for (String point : historyPoints) {
                if (point != null && !point.isBlank()) {
                    parts.add(point.trim());
                }
            }
            for (String fact : confirmedFacts) {
                if (fact != null && !fact.isBlank()) {
                    parts.add(fact.trim());
                }
            }
            suggested = EmrRedactor.redact(String.join("；", parts), secrets);
            synthesisMode = "FALLBACK_EXTRACTION";
            modelVersion = null;
        }
        body.put("suggestedPastHistory", suggested);
        body.put("synthesisMode", synthesisMode);
        body.put("modelVersion", modelVersion);
        body.put("degradedReason", degradedReason);
        body.put("allergyStatus", allergyStatus);
        body.put("sources", sources);
        body.put("warnings", warnings);
    }
    private String collectAllergyFacts(
            long patientId,
            PatientAccessContext accessContext,
            List<String> secrets,
            List<String> warnings,
            List<String> confirmedFacts,
            List<String> pendingAllergens
    ) {
        String status;
        try {
            PatientPort.AllergyProfile profile = patientPort.getAllergies(
                    Long.toString(patientId), accessContext);
            String rawStatus = profile == null ? null : profile.allergyStatus();
            List<PatientPort.AllergyItem> profileItems =
                    profile == null || profile.items() == null ? List.of() : profile.items();
            // 三态统一判定（与 patient_info 同源）：明细事实优先于档案状态码，
            // NONE_KNOWN+待核明细不得写成已核实无过敏，UNKNOWN+已确认明细按有过敏处理。
            var conclusion = AllergyStatusText.conclude(rawStatus, profileItems.stream()
                    .map(item -> new AllergyStatusText.Item(item.allergenName(), item.status()))
                    .toList());
            status = conclusion.statusCode();
            List<String> confirmed = new ArrayList<>();
            for (PatientPort.AllergyItem item : profileItems) {
                String allergen = EmrRedactor.redact(
                        item.allergenName() == null ? "" : item.allergenName().trim(), secrets);
                if (allergen.isBlank()) {
                    continue;
                }
                if (AllergyStatusText.isConfirmed(item.status())) {
                    String reaction = EmrRedactor.redact(
                            item.reaction() == null ? "" : item.reaction().trim(), secrets);
                    confirmed.add(reaction.isBlank()
                            ? allergen + "（已确认）"
                            : allergen + "（" + reaction + "，已确认）");
                } else if (AllergyStatusText.isPending(item.status())) {
                    pendingAllergens.add(allergen);
                    warnings.add("过敏项「" + allergen + "」为待核实状态，待医生现场核实");
                }
            }
            switch (conclusion.state()) {
                case VERIFIED_HAS_ALLERGY -> {
                    if (!confirmed.isEmpty()) {
                        confirmedFacts.add(EmrRedactor.redact(
                                "过敏史：" + String.join("、", confirmed), secrets));
                    } else {
                        warnings.add("过敏档案标记为有过敏史但缺少已确认明细，请现场核实");
                    }
                }
                case VERIFIED_NO_ALLERGY ->
                        confirmedFacts.add("过敏史：无已知药物及食物过敏（已核实）");
                case UNKNOWN_PENDING -> {
                    if (pendingAllergens.isEmpty()) {
                        warnings.add("过敏史尚未核实，请现场询问患者并完善过敏档案");
                    }
                }
            }
        } catch (RuntimeException ex) {
            status = "UNKNOWN";
            warnings.add("过敏史查询失败，未获取过敏状态，请现场询问患者并完善过敏档案");
            log.warn("AI 调取历史病历过敏档案失败，按 UNKNOWN 降级处理");
        }
        return status;
    }
    private static String aiDraftSafetyViolation(
            String draftText,
            String allergyStatus,
            List<String> pendingAllergens
    ) {
        if (pendingAllergens != null) {
            for (String pending : pendingAllergens) {
                if (pending != null && !pending.isBlank() && draftText.contains(pending)) {
                    return "AI 文本包含待核实过敏原「" + pending + "」，已拒采并降级为本地规则提取";
                }
            }
        }
        if ("UNKNOWN".equalsIgnoreCase(allergyStatus)) {
            for (String forbidden : List.of(
                    "无过敏", "无已知", "否认过敏", "否认药物过敏", "无药物过敏", "无食物过敏", "平素体健")) {
                if (draftText.contains(forbidden)) {
                    return "过敏史尚未核实，AI 文本包含「" + forbidden + "」表述，已拒采并降级为本地规则提取";
                }
            }
        }
        return null;
    }
    public Map<String, String> structuredSections(EmrRecordVersionEntity version, List<String> secrets) {
        Map<String, String> sections = new LinkedHashMap<>();
        if (version == null || version.getContentJson() == null || version.getContentJson().isBlank()) {
            return sections;
        }
        try {
            JsonNode root = ConfigJson.read(writes.objectMapper, version.getContentJson());
            JsonNode array = root == null ? null : root.get("sections");
            if (array != null && array.isArray()) {
                for (JsonNode section : array) {
                    String code = section.path("code").asText("").trim();
                    String title = section.path("title").asText("").trim();
                    String content = section.path("content").asText("");
                    if (content.isBlank()) {
                        content = AiToolAuditSupport.sectionFieldsText(section.path("fields"));
                    }
                    if (content.isBlank()) {
                        continue;
                    }
                    String key = !code.isEmpty() ? code : (!title.isEmpty() ? title : "section" + (sections.size() + 1));
                    sections.putIfAbsent(key, EmrRedactor.redact(content.trim(), secrets));
                }
            }
        } catch (RuntimeException ignored) {
            // 内容无法解析时继续回退 plainText/标题
        }
        return sections;
    }
    private String tierHistoryExcerpt(
            String detailTier,
            EmrRecordVersionEntity version,
            String fallbackTitle,
            Map<String, String> sections,
            List<String> secrets
    ) {
        List<String> parts = new ArrayList<>();
        int maxLength;
        if ("DETAILED".equals(detailTier)) {
            maxLength = 500;
            for (String content : sections.values()) {
                if (content != null && !content.isBlank()) {
                    parts.add(content.trim());
                }
            }
        } else if ("SUMMARY".equals(detailTier)) {
            maxLength = 240;
            for (Map.Entry<String, String> entry : sections.entrySet()) {
                if (AiToolAuditSupport.matchesSummarySection(entry.getKey()) && entry.getValue() != null && !entry.getValue().isBlank()) {
                    parts.add(entry.getValue().trim());
                }
            }
        } else {
            maxLength = 100;
            for (Map.Entry<String, String> entry : sections.entrySet()) {
                if (AiToolAuditSupport.matchesBriefSection(entry.getKey()) && entry.getValue() != null && !entry.getValue().isBlank()) {
                    parts.add(entry.getValue().trim());
                }
            }
        }
        String excerpt;
        if (!parts.isEmpty()) {
            excerpt = String.join("；", new LinkedHashSet<>(parts));
        } else if (version != null && version.getPlainText() != null && !version.getPlainText().isBlank()) {
            excerpt = version.getPlainText().trim();
        } else {
            excerpt = fallbackTitle == null ? "" : fallbackTitle.trim();
        }
        excerpt = EmrRedactor.redact(excerpt, secrets);
        return excerpt.length() > maxLength ? excerpt.substring(0, maxLength) : excerpt;
    }
    private VerifiedPatientHistory verifiedPatientHistory(AuthenticatedActor actor, long patientId) {
        String patientText = Long.toString(patientId);
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            PatientAccessContext context = new PatientAccessContext(
                    PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
            requireVerified(patientText, context);
            return new VerifiedPatientHistory(context, patientSecrets(actor, patientText, context));
        }
        PatientAccessContext gate = new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
        requireVerified(patientText, gate);
        PatientAccessContext linked = readableContext(actor, patientId);
        if (linked == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权读取该患者的病历摘要");
        }
        requireVerified(patientText, linked);
        return new VerifiedPatientHistory(linked, patientSecrets(actor, patientText, linked));
    }
    private List<String> assertPatientHistoryReadable(AuthenticatedActor actor, long patientId) {
        return verifiedPatientHistory(actor, patientId).secrets();
    }
    private void requireVerified(String patientId, PatientAccessContext context) {
        PatientPort.AccessCheckResult result;
        try {
            result = patientPort.verifyAccess(patientId, context);
        } catch (DomainExceptions.AccessDeniedForResourceException ex) {
            throw ex;
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者访问校验失败");
        }
        if (result == null || !result.allowed() || result.patientId() == null || !patientId.equals(result.patientId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权读取该患者的病历摘要");
        }
    }
    private PatientAccessContext readableContext(AuthenticatedActor actor, long patientId) {
        if (!actor.isOutpatientWorkstation()) {
            List<InpatientEncounterEntity> encounters = encounterRepository.selectList(new LambdaQueryWrapper<InpatientEncounterEntity>()
                    .eq(InpatientEncounterEntity::getPatientId, patientId)
                    .last("LIMIT 50"));
            for (InpatientEncounterEntity encounter : encounters) {
                try {
                    auditSupport.scoped(actor, encounter.getId());
                    return new PatientAccessContext(
                            PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, ClinicalIds.text(encounter.getId()), null);
                } catch (DomainExceptions.AccessDeniedForResourceException ex) {
                    // 当前角色看不到这条住院记录。
                }
            }
        }
        StaffPort.DoctorBrief doctor = currentDoctor(actor);
        if (doctor == null) {
            return null;
        }
        long doctorId = ClinicalIds.parseId(doctor.doctorId(), "医生编号");
        List<ConsultationRecordEntity> consultations = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getPatientId, patientId)
                .eq(ConsultationRecordEntity::getEmrCategory, "OUTPATIENT")
                .last("LIMIT 20"));
        for (ConsultationRecordEntity consultation : consultations) {
            if (consultation.getRegistrationId() == null || !Objects.equals(consultation.getDoctorId(), doctorId)) {
                continue;
            }
            if (!serves(doctor, consultation.getDepartmentId())) {
                continue;
            }
            return new PatientAccessContext(
                    PatientAccessContext.PURPOSE_OUTPATIENT, null, null, ClinicalIds.text(consultation.getRegistrationId()));
        }
        List<EmrRecordEntity> records = emrRecordRepository.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, patientId)
                .and(query -> query.eq(EmrRecordEntity::getEmrCategory, "OUTPATIENT")
                        .or()
                        .isNull(EmrRecordEntity::getEncounterId))
                .last("LIMIT 20"));
        for (EmrRecordEntity record : records) {
            if (record.getRegistrationId() == null || !serves(doctor, record.getDepartmentId())) {
                continue;
            }
            if (!Objects.equals(record.getAuthorDoctorId(), doctorId) && !Objects.equals(record.getSignedBy(), doctorId)) {
                continue;
            }
            return new PatientAccessContext(
                    PatientAccessContext.PURPOSE_OUTPATIENT, null, null, ClinicalIds.text(record.getRegistrationId()));
        }
        return null;
    }
    private List<String> patientSecrets(AuthenticatedActor actor, String patientId, PatientAccessContext context) {
        PatientPort.PatientBasic patient = patientPort.getPatientBasic(patientId, context);
        List<String> secrets = new ArrayList<>();
        if (patient != null && patient.patientName() != null && !patient.patientName().isBlank()) {
            secrets.add(patient.patientName());
        }
        StaffPort.DoctorBrief doctor = currentDoctor(actor);
        if (doctor != null && doctor.doctorName() != null && !doctor.doctorName().isBlank()) {
            secrets.add(doctor.doctorName());
        }
        if (doctor != null && doctor.employeeNo() != null && !doctor.employeeNo().isBlank()) {
            secrets.add(doctor.employeeNo());
        }
        return secrets;
    }
    private StaffPort.DoctorBrief currentDoctor(AuthenticatedActor actor) {
        if (!actor.hasRole(RoleCode.DOCTOR) && !actor.hasRole(RoleCode.RESIDENT) && !actor.hasRole(RoleCode.ATTENDING) && !actor.hasRole(RoleCode.CHIEF)) {
            return null;
        }
        try {
            StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(actor.userId());
            if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) {
                return null;
            }
            return staffPort.getDoctor(identity.doctorId(), null);
        } catch (RuntimeException ex) {
            return null;
        }
    }
    private static boolean serves(StaffPort.DoctorBrief doctor, Long departmentId) {
        if (doctor == null || departmentId == null || doctor.departments() == null) {
            return false;
        }
        String expected = Long.toString(departmentId);
        for (StaffPort.DoctorDepartment department : doctor.departments()) {
            if (department != null && expected.equals(department.departmentId())) {
                return true;
            }
        }
        return false;
    }
    public Map<String, Object> emrTemplate(Map<String, Object> args) {
        String recordType = AiToolAuditSupport.text(args.get("recordType"));
        if (recordType == null || recordType.isBlank()) {
            throw new DomainExceptions.ValidationException("recordType 不能为空");
        }
        String templateCode = AiToolAuditSupport.text(args.get("templateCode"));
        LambdaQueryWrapper<EmrTemplateEntity> query = new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getStatus, "ACTIVE")
                .eq(EmrTemplateEntity::getRecordType, recordType);
        if (templateCode != null && !templateCode.isBlank()) {
            query.eq(EmrTemplateEntity::getCode, templateCode);
        }
        List<EmrTemplateEntity> rows = templateMapper.selectList(query);
        if (rows.isEmpty()) {
            throw new DomainExceptions.ResourceNotFoundException("病历模板不存在或未启用");
        }
        EmrTemplateEntity template = rows.get(0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateId", ClinicalIds.text(template.getId()));
        body.put("code", template.getCode());
        body.put("recordType", template.getRecordType());
        body.put("name", template.getName());
        body.put("templateVersion", template.getTemplateVersion());
        body.put("sectionSchema", ConfigJson.read(writes.objectMapper, template.getSectionSchemaJson()));
        return body;
    }
    public RedactedBody searchKnowledge(AuthenticatedActor actor, Map<String, Object> args) {
        String query = AiToolAuditSupport.text(args.get("query"));
        if (query == null || query.isBlank()) {
            throw new DomainExceptions.ValidationException("query 不能为空");
        }
        String patientText = AiToolAuditSupport.text(args.get("patientId"));
        String encounterText = AiToolAuditSupport.text(args.get("encounterId"));
        Long patientId = patientText == null || patientText.isBlank() ? null : ClinicalIds.parseId(patientText, "患者编号");
        Long encounterId = null;
        List<String> secrets = new ArrayList<>();
        if (encounterText != null && !encounterText.isBlank()) {
            InpatientEncounterEntity encounter = auditSupport.scoped(actor, ClinicalIds.parseId(encounterText, "住院编号"));
            encounterId = encounter.getId();
            if (patientId != null && encounter.getPatientId() != null && !patientId.equals(encounter.getPatientId())) {
                throw new DomainExceptions.AccessDeniedForResourceException("患者与住院记录不匹配");
            }
            if (patientId == null) {
                patientId = encounter.getPatientId();
            }
            secrets.addAll(auditSupport.encounterSecrets(encounter.getId()));
        } else if (patientId != null) {
            secrets.addAll(assertPatientHistoryReadable(actor, patientId));
        }
        Retrieval retrieval = ragKnowledgeService.retrieve(query, patientId, encounterId);
        List<Map<String, Object>> guidelines = new ArrayList<>();
        for (GuidelineHit hit : retrieval.guidelines()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("docCode", hit.docCode());
            item.put("version", hit.version());
            item.put("title", EmrRedactor.redact(hit.title(), secrets));
            item.put("score", hit.score());
            guidelines.add(item);
        }
        List<Map<String, Object>> history = new ArrayList<>();
        List<HistoryHit> hits = retrieval.history() == null ? List.of() : retrieval.history();
        int limit = Math.min(5, hits.size());
        for (int i = 0; i < limit; i++) {
            HistoryHit hit = hits.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", hit.kind());
            item.put("ref", hit.ref());
            item.put("excerpt", EmrRedactor.redact(hit.excerpt(), secrets));
            item.put("score", hit.score());
            history.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("degraded", retrieval.degraded());
        body.put("degradeReason", retrieval.degradeReason());
        body.put("guidelines", guidelines);
        body.put("history", history);
        return new RedactedBody(body, secrets);
    }
    public Map<String, Object> drugInfo(Map<String, Object> args) {
        PharmacyPort.DrugInfo drug = pharmacyPort.getDrug(AiToolAuditSupport.text(args.get("drugId")));
        return Map.of(
                "drugId", drug.drugId(),
                "drugName", drug.drugName(),
                "sourceLabel", drug.sourceLabel(),
                "verified", drug.verified()
        );
    }
    public Map<String, Object> validateDraft(AuthenticatedActor actor, Map<String, Object> args) {
        long recordId = ClinicalIds.parseId(AiToolAuditSupport.text(args.get("recordId")), "病历编号");
        EmrRecordEntity record = emrRecordRepository.selectById(recordId);
        if (record == null) {
            throw new DomainExceptions.ResourceNotFoundException("病历不存在");
        }
        WorkstationGuard.assertEmrCategoryAllowed(actor, record.getEmrCategory());
        if (ClinicalAccess.outpatient(record)) {
            ClinicalAccess.assertOutpatientRead(actor, record, staffPort, outpatientPort);
        } else {
            auditSupport.scoped(actor, record.getEncounterId());
        }
        List<String> blocking = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (record.getCurrentVersionId() == null) {
            blocking.add("缺少当前版本");
            return Map.of("blocking", blocking, "warnings", warnings);
        }
        EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
        if (version == null) {
            blocking.add("当前版本不存在");
            return Map.of("blocking", blocking, "warnings", warnings);
        }
        EmrTemplateEntity template = templateMapper.selectById(record.getTemplateId());
        List<EmrConflictEntity> conflicts = conflictMapper.selectList(new LambdaQueryWrapper<EmrConflictEntity>()
                .eq(EmrConflictEntity::getVersionId, version.getId()));
        EmrValidation.Outcome outcome = new EmrValidation(patientPort, writes.objectMapper, clock)
                .evaluate(record, version, template, conflicts);
        for (ValidationIssue issue : outcome.issues()) {
            if (issue.blocking() || "BLOCKING".equals(issue.severity())) {
                blocking.add(issue.message());
            } else {
                warnings.add(issue.message());
            }
        }
        if (!"DRAFT".equals(version.getVersionStatus())) {
            warnings.add("当前版本不是草稿");
        }
        return Map.of("blocking", blocking, "warnings", warnings);
    }
    private record VerifiedPatientHistory(PatientAccessContext context, List<String> secrets) {
    }
}