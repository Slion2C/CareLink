package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.GenerationTask;
import com.carelink.inpatient.application.ai.RagRanking.HistoryHit;
import com.carelink.inpatient.application.ai.RagRanking.Retrieval;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.consultation.ConsultationRules;
import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.emr.EmrTexts;
import com.carelink.inpatient.application.emr.EmrTexts.SectionView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrAiGenerationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Component
public class AiGenerationSectionBuilder {

    static final Set<String> TYPES = Set.of(
            "ADMISSION", "FIRST_COURSE", "WARD_ROUND", "DAILY_COURSE", "RESCUE", "DISCHARGE", "SUMMARY");
    static final Set<String> OUTPATIENT_TYPES = Set.of(
            "OUTPATIENT_INITIAL", "OUTPATIENT_FOLLOWUP", "EMERGENCY_NOTE");

    private final AiWrites writes;

    public AiGenerationSectionBuilder(AiWrites writes) {
        this.writes = writes;
    }

    public static String resolveSectionTitle(JsonNode node, String code) {
        String rawTitle = node == null ? "" : node.path("title").asText("").trim();
        String normalizedCode = code == null ? "" : code.trim();
        boolean hasChinese = rawTitle.matches(".*[\\u4e00-\\u9fa5].*");
        boolean englishIdentifier = rawTitle.matches("[A-Za-z][A-Za-z0-9_]*");
        if (!rawTitle.isEmpty() && !rawTitle.equals(normalizedCode)
                && (hasChinese || !englishIdentifier)) {
            return rawTitle;
        }
        return switch (normalizedCode) {
            case "chiefComplaint" -> "主诉";
            case "presentIllness" -> "现病史";
            case "pastHistory" -> "既往史";
            case "physicalExam" -> "体格检查";
            case "diagnosis", "initialDiagnosis" -> "初步诊断";
            case "admissionDiagnosis" -> "入院诊断";
            case "dischargeDiagnosis" -> "出院诊断";
            case "treatmentPlan" -> "处理计划";
            case "auxiliaryExam" -> "辅助检查";
            case "allergyHistory" -> "过敏史";
            case "diagnosticBasis" -> "诊断依据";
            case "qcSupplement" -> "质控补充说明";
            case "note" -> "病程记录";
            default -> "病历章节";
        };
    }

    List<SectionView> sectionsFrom(EmrTemplateEntity template, String diagnosis, String instruction, String draftText) {
        return sectionsFrom(template, diagnosis, instruction, draftText, "");
    }

    List<SectionView> sectionsFrom(
            EmrTemplateEntity template,
            String diagnosis,
            String instruction,
            String draftText,
            String medicationSummary
    ) {
        List<SectionView> sections = new ArrayList<>();
        JsonNode schema = ConfigJson.read(writes.objectMapper, template.getSectionSchemaJson());
        JsonNode nodes = schema == null ? null : schema.get("sections");
        if (nodes != null && nodes.isArray() && !nodes.isEmpty()) {
            for (JsonNode node : nodes) {
                String code = node.path("code").asText("section");
                String title = resolveSectionTitle(node, code);
                sections.add(new SectionView(code, title, body(code, diagnosis, instruction, medicationSummary)));
            }
        } else {
            for (SectionView section : EmrTexts.read(writes.objectMapper, template.getDefaultContentJson())) {
                sections.add(new SectionView(section.code(), section.title(),
                        body(section.code(), diagnosis, instruction, medicationSummary)));
            }
        }
        if (sections.isEmpty()) {
            sections.add(new SectionView("chiefComplaint", "主诉",
                    body("chiefComplaint", diagnosis, instruction, medicationSummary)));
        }
        if (draftText != null && !draftText.isBlank()) {
            List<SectionView> withDraft = new ArrayList<>();
            boolean replaced = false;
            for (SectionView section : sections) {
                if (!replaced && "presentIllness".equals(section.code())) {
                    withDraft.add(new SectionView(section.code(), section.title(), clip(draftText, 300)));
                    replaced = true;
                } else {
                    withDraft.add(section);
                }
            }
            if (!replaced) {
                withDraft.add(new SectionView("presentIllness", "现病史", clip(draftText, 300)));
            }
            return withDraft;
        }
        return sections;
    }

    static String body(String code, String diagnosis, String instruction) {
        return body(code, diagnosis, instruction, "");
    }

    static String body(String code, String diagnosis, String instruction, String medicationSummary) {
        String safeDiagnosis = diagnosis == null || diagnosis.isBlank() ? "未提供" : diagnosis;
        if ("presentIllness".equals(code) && instruction != null && !instruction.isBlank()) {
            return "参考诊断：" + safeDiagnosis + "。医生补充：" + clip(instruction, 300);
        }
        if ("allergyHistory".equals(code)) {
            return "过敏信息以患者档案状态为准，模型未补充临床事实。";
        }
        if ("treatmentPlan".equals(code) && medicationSummary != null && !medicationSummary.isBlank()) {
            return clip(medicationSummary, 800);
        }
        return "参考诊断：" + safeDiagnosis + "。正文待医生确认，模型未返回可引用事实。";
    }

    List<SectionView> consultationSections(
            EmrTemplateEntity template,
            ConsultationRecordEntity consultation,
            List<String> secrets,
            String draftText,
            JsonNode aiSections,
            String allergyStatus
    ) {
        return consultationSections(template, consultation, secrets, draftText, aiSections, allergyStatus, "");
    }

    List<SectionView> consultationSections(
            EmrTemplateEntity template,
            ConsultationRecordEntity consultation,
            List<String> secrets,
            String draftText,
            JsonNode aiSections,
            String allergyStatus,
            String medicationSummary
    ) {
        List<SectionView> sections = new ArrayList<>();
        JsonNode schema = template == null ? null : ConfigJson.read(writes.objectMapper, template.getSectionSchemaJson());
        JsonNode nodes = schema == null ? null : schema.get("sections");
        if (nodes != null && nodes.isArray() && !nodes.isEmpty()) {
            for (JsonNode node : nodes) {
                String code = node.path("code").asText("section");
                String title = resolveSectionTitle(node, code);
                String content = consultationSectionContent(
                        code, consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary);
                sections.add(new SectionView(code, title, content));
            }
        }
        if (sections.isEmpty()) {
            sections.add(new SectionView("chiefComplaint", "主诉", consultationSectionContent(
                    "chiefComplaint", consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary)));
            sections.add(new SectionView("presentIllness", "现病史", consultationSectionContent(
                    "presentIllness", consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary)));
            sections.add(new SectionView("pastHistory", "既往史", consultationSectionContent(
                    "pastHistory", consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary)));
            sections.add(new SectionView("physicalExam", "体格检查", consultationSectionContent(
                    "physicalExam", consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary)));
            sections.add(new SectionView("initialDiagnosis", "初步诊断", consultationSectionContent(
                    "initialDiagnosis", consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary)));
            sections.add(new SectionView("treatmentPlan", "处理计划", consultationSectionContent(
                    "treatmentPlan", consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary)));
            sections.add(new SectionView("note", "问诊备注", consultationSectionContent(
                    "note", consultation, secrets, draftText, aiSections, allergyStatus, medicationSummary)));
        }
        return sections;
    }

    static String consultationSectionContent(
            String code,
            ConsultationRecordEntity row,
            List<String> secrets,
            String draftText,
            JsonNode aiSections,
            String allergyStatus
    ) {
        return consultationSectionContent(code, row, secrets, draftText, aiSections, allergyStatus, "");
    }

    static String consultationSectionContent(
            String code,
            ConsultationRecordEntity row,
            List<String> secrets,
            String draftText,
            JsonNode aiSections,
            String allergyStatus,
            String medicationSummary
    ) {
        String aiDraft = redactField(draftText, secrets);
        String rowChief = redactField(row.getChiefComplaint(), secrets);
        String rowPresent = redactField(row.getPresentIllness(), secrets);
        String rowPast = redactField(row.getPastHistory(), secrets);
        String rowExam = redactField(row.getPhysicalExam(), secrets);
        String rowDiagnosis = redactField(row.getInitialDiagnosis(), secrets);
        String rowNote = redactField(row.getNote(), secrets);
        return switch (code) {
            case "chiefComplaint" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "chiefComplaint"), rowChief);
            case "presentIllness" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "presentIllness"), aiDraft, rowPresent);
            case "pastHistory" -> {
                if (ConsultationRules.INPATIENT.equals(row.getEmrCategory())
                        && ConsultationRules.blank(row.getPastHistory())) {
                    yield "";
                }
                String aiPast = aiSectionText(aiSections, secrets, "pastHistory");
                if (aiPast.isBlank() || unsafePastHistoryClaim(aiPast, allergyStatus)) {
                    yield dedupePastHistory(rowPast);
                }
                yield mergePastHistory(rowPast, aiPast);
            }
            // 医生录入的体格检查为不可变临床原值，绝对禁止 AI 改写。
            case "physicalExam" -> rowExam;
            case "diagnosis" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "diagnosis"),
                    aiSectionText(aiSections, secrets, "initialDiagnosis"),
                    rowDiagnosis);
            case "initialDiagnosis" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "initialDiagnosis"),
                    aiSectionText(aiSections, secrets, "diagnosis"),
                    rowDiagnosis);
            case "treatmentPlan" -> firstNonBlank(
                    aiSectionText(aiSections, secrets, "treatmentPlan"),
                    rowNote,
                    medicationSummary == null ? "" : clip(medicationSummary, 800));
            case "note" -> rowNote;
            default -> aiSectionText(aiSections, secrets, code);
        };
    }

    static JsonNode aiSections(AiStructuredResponse ai) {
        if (ai == null || ai.output() == null) {
            return null;
        }
        JsonNode sections = ai.output().path("sections");
        return sections != null && sections.isObject() ? sections : null;
    }

    static String aiSectionText(JsonNode aiSections, List<String> secrets, String code) {
        if (aiSections == null || code == null || code.isBlank()) {
            return "";
        }
        JsonNode node = aiSections.path(code);
        if (node == null || node.isMissingNode() || node.isNull() || !node.isValueNode()) {
            return "";
        }
        String text = node.asText("").trim();
        return text.isBlank() ? "" : EmrRedactor.redact(text, secrets);
    }

    static String mergePastHistory(String consultationPast, String aiPast) {
        List<String> kept = new ArrayList<>();
        List<String> keptNormalized = new ArrayList<>();
        for (String source : List.of(aiPast == null ? "" : aiPast,
                consultationPast == null ? "" : consultationPast)) {
            for (String segment : splitPastHistorySegments(source)) {
                String normalized = normalizePastHistorySegment(segment);
                if (normalized.isEmpty()) {
                    continue;
                }
                boolean covered = false;
                for (String existing : keptNormalized) {
                    if (existing.equals(normalized) || existing.contains(normalized)) {
                        covered = true;
                        break;
                    }
                }
                if (!covered) {
                    kept.add(segment);
                    keptNormalized.add(normalized);
                }
            }
        }
        if (kept.isEmpty()) {
            return "";
        }
        if (kept.size() == 1) {
            return kept.get(0);
        }
        return String.join("；", kept) + "。";
    }

    static String dedupePastHistory(String text) {
        return mergePastHistory("", text);
    }

    static List<String> splitPastHistorySegments(String text) {
        List<String> segments = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return segments;
        }
        for (String part : text.split("[。；;\n]+")) {
            String segment = part.trim();
            // 去掉段首的既往史标签，避免与章节标题重复
            segment = segment.replaceFirst("^既往史[:：]\s*", "");
            if (!segment.isBlank()) {
                segments.add(segment);
            }
        }
        return segments;
    }

    static String normalizePastHistorySegment(String segment) {
        return segment.replaceAll("[\\s，。；;、,.：:（）()【】\\[\\]\"'“”‘’·—/-]+", "")
                .toLowerCase(Locale.ROOT);
    }

    static boolean unsafePastHistoryClaim(String text, String allergyStatus) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String status = allergyStatus == null || allergyStatus.isBlank()
                ? "UNKNOWN" : allergyStatus.trim().toUpperCase(Locale.ROOT);
        if (!"UNKNOWN".equals(status)) {
            return false;
        }
        for (String forbidden : List.of(
                "无过敏", "无已知", "否认过敏", "否认药物过敏", "无药物过敏", "无食物过敏", "平素体健",
                "无既往史", "既往体健", "否认既往史", "无特殊病史", "未见特殊病史", "无其他病史")) {
            if (text.contains(forbidden)) {
                return true;
            }
        }
        return false;
    }

    static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    /** 余组 AI-002 EMR_GENERATION 必填 sections[]/evidenceRefs[]（03 号契约），缺失整单 400。 */
    static void addGenerationSections(ObjectNode input, String[][] sections) {
        var node = input.putArray("sections");
        for (String[] section : sections) {
            var row = node.addObject();
            row.put("code", section[0]);
            row.put("title", section[1]);
            row.put("content", section[2] == null ? "" : section[2]);
        }
        if (!input.has("evidenceRefs")) {
            input.putArray("evidenceRefs");
        }
    }

    static String draftTextOf(com.carelink.inpatient.application.port.AiPort.AiStructuredResponse ai) {
        if (ai == null || ai.output() == null) {
            return "";
        }
        String text = ai.output().path("draftText").asText("");
        return text.isBlank() ? ai.output().path("draft").asText("") : text;
    }

    static void addGenerationTools(ObjectNode input) {
        var allowed = input.putArray("allowedTools");
        for (String name : AiToolCatalog.emrGenerationTools()) {
            if (AiToolCatalog.allowedForEmrGeneration(name)) {
                allowed.add(name);
            }
        }
    }

    static String redactField(String value, List<String> secrets) {
        return EmrRedactor.redact(value == null ? "" : value, secrets);
    }

    static String firstText(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank() && !"null".equals(preferred)) {
            return preferred;
        }
        return fallback;
    }

    static List<HistoryHit> redactHistory(List<HistoryHit> history, List<String> secrets) {
        List<HistoryHit> cleaned = new ArrayList<>();
        if (history == null) {
            return cleaned;
        }
        for (HistoryHit hit : history) {
            cleaned.add(new HistoryHit(hit.kind(), hit.ref(), EmrRedactor.redact(hit.excerpt(), secrets), hit.score(),
                    hit.recordDate(), hit.recordType(), hit.recordSeq()));
        }
        return cleaned;
    }

    static long userId(EmrAiGenerationEntity row) {
        return row.getCreatedBy() == null ? row.getRequestedBy() : row.getCreatedBy();
    }

    static GenerationTask toTask(EmrAiGenerationEntity row) {
        return new GenerationTask(
                ClinicalIds.text(row.getId()),
                row.getGenerationNo(),
                ClinicalIds.text(row.getEncounterId()),
                ClinicalIds.text(row.getRecordId()),
                row.getRecordType(),
                row.getStatus(),
                row.getProgressStage(),
                row.getProgressPercent(),
                ClinicalIds.text(row.getResultVersionId()),
                row.getTokenIn(),
                row.getTokenOut(),
                row.getDurationMs(),
                row.getErrorCode(),
                row.getErrorMessage(),
                row.getModelName(),
                offset(row.getStartedAt()),
                offset(row.getFinishedAt()),
                offset(row.getCreatedAt()),
                ClinicalIds.text(row.getConsultationId()),
                row.getEmrCategory() == null || row.getEmrCategory().isBlank()
                        ? ConsultationRules.INPATIENT
                        : row.getEmrCategory(),
                ClinicalIds.text(row.getRegistrationId())
        );
    }

    static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static String oneOf(String raw, Set<String> allowed, String label) {
        if (raw == null || raw.isBlank() || !allowed.contains(raw.trim())) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return raw.trim();
    }

    static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    static String modelNameOf(AiStructuredResponse response) {
        return normalizeModelName(response == null ? null : response.modelVersion());
    }

    static String normalizeModelName(String raw) {
        return AiModelNames.normalize(raw);
    }
}
record Job(
        long generationId,
        Long encounterId,
        long templateId,
        String recordType,
        LocalDate recordDate,
        String instruction,
        Long existingRecordId,
        List<String> additionalSourceIds,
        ActorSnapshot actor,
        Long consultationId,
        Long registrationId,
        String emrCategory,
        Long patientId,
        Long departmentId,
        String ownerToken
) {
    /** 兼容旧构造：无令牌 Job 在派发时 claim 生成令牌，恢复重建的 Job 直接携带 claim 令牌。 */
    Job(long generationId, Long encounterId, long templateId, String recordType, LocalDate recordDate,
            String instruction, Long existingRecordId, List<String> additionalSourceIds, ActorSnapshot actor,
            Long consultationId, Long registrationId, String emrCategory, Long patientId, Long departmentId) {
        this(generationId, encounterId, templateId, recordType, recordDate, instruction, existingRecordId,
                additionalSourceIds, actor, consultationId, registrationId, emrCategory, patientId, departmentId,
                null);
    }

    Job withOwnerToken(String token) {
        return new Job(generationId, encounterId, templateId, recordType, recordDate, instruction,
                existingRecordId, additionalSourceIds, actor, consultationId, registrationId, emrCategory,
                patientId, departmentId, token);
    }
}
record DraftContext(
        List<SectionView> sections,
        String manifestJson,
        Retrieval retrieval,
        String warning,
        List<String> secrets,
        String instruction,
        String modelName,
        List<AiMedicationContextSupport.MedicationEvidence> medicationEvidences
) {
    DraftContext(List<SectionView> sections, String manifestJson, Retrieval retrieval, String warning,
            List<String> secrets, String instruction, String modelName) {
        this(sections, manifestJson, retrieval, warning, secrets, instruction, modelName, List.of());
    }
}
record ConsultationPreparation(GenerationTask task, Job job) {
}
