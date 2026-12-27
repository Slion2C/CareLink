package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.ConfigJson;
import com.carelink.inpatient.application.emr.EmrDocuments.Section;
import com.carelink.inpatient.application.emr.EmrModels.ValidationIssue;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.AllergyItem;
import com.carelink.inpatient.application.port.PatientPort.AllergyProfile;
import com.carelink.inpatient.application.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class EmrValidation {

    private static final List<Pattern> DENIAL_PATTERNS = List.of(
            Pattern.compile("未发现明确(?:药物[/、]食物|食物[/、]药物|药物|食物)?过敏史"),
            Pattern.compile("未发现(?:药物|食物)?过敏史"),
            Pattern.compile("未发现(?:药物|食物)?过敏"),
            Pattern.compile("否认(?:药物[/、]食物|食物[/、]药物|药物、食物|食物、药物|药物|食物)?过敏史"),
            Pattern.compile("否认(?:药物[/、]食物|食物[/、]药物|药物、食物|食物、药物|药物|食物)?过敏"),
            Pattern.compile("无(?:药物|食物)?过敏史"),
            Pattern.compile("无(?:药物|食物)?过敏")
    );

    private final PatientPort patientPort;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public EmrValidation(PatientPort patientPort, ObjectMapper objectMapper, Clock clock) {
        this.patientPort = patientPort;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public record Draft(String sectionCode, String wrongText, String actualFact, String suggestedFix) {
    }

    public record Outcome(List<ValidationIssue> issues, List<Draft> drafts) {
        int blockingCount() {
            return (int) issues.stream().filter(issue -> EmrRules.BLOCKING.equals(issue.severity())).count();
        }

        int warningCount() {
            return (int) issues.stream().filter(issue -> EmrRules.WARNING.equals(issue.severity())).count();
        }

        boolean valid() {
            return blockingCount() == 0;
        }
    }

    /** 事务外过敏预检结果：profile 为远程结论，unavailable 表示过敏服务不可用（降级警告口径）。 */
    public record AllergyCheck(AllergyProfile profile, boolean unavailable) {
    }

    /** 事务外远程预检过敏档案（失败口径与 evaluate 内一致：不可用降级为警告，不冒充无过敏）。 */
    public AllergyCheck fetchAllergy(EmrRecordEntity record) {
        try {
            return new AllergyCheck(patientPort.getAllergies(EmrRules.text(record.getPatientId()), access(record)), false);
        } catch (DomainExceptions.ExternalServiceException ex) {
            return new AllergyCheck(null, true);
        }
    }

    public Outcome evaluate(
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            EmrTemplateEntity template,
            List<EmrConflictEntity> existing
    ) {
        return evaluate(record, version, template, existing, fetchAllergy(record));
    }

    /** 用预检/本地复检的过敏结论评估（事务内调用，不调远程 Port）。 */
    public Outcome evaluate(
            EmrRecordEntity record,
            EmrRecordVersionEntity version,
            EmrTemplateEntity template,
            List<EmrConflictEntity> existing,
            AllergyCheck allergy
    ) {
        List<Section> sections = EmrDocuments.read(objectMapper, version.getContentJson());
        List<ValidationIssue> issues = new ArrayList<>();
        List<Draft> drafts = new ArrayList<>();
        requireSections(template, sections, issues);
        checkAllergy(allergy, sections, existing, issues, drafts);
        for (EmrConflictEntity conflict : existing) {
            if (!EmrRules.resolved(conflict.getResolved())) {
                issues.add(issue(EmrRules.BLOCKING, "UNRESOLVED_CONFLICT", conflict.getSectionCode(), "存在未解决的跨源冲突"));
            }
        }
        if (EmrRules.INPATIENT.equals(record.getEmrCategory())
                && record.getDueAt() != null
                && LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).isAfter(record.getDueAt())) {
            issues.add(issue(EmrRules.WARNING, "OVERDUE_RECORD", null, "病历已超过书写时限"));
        }
        return new Outcome(List.copyOf(issues), List.copyOf(drafts));
    }

    private void requireSections(EmrTemplateEntity template, List<Section> sections, List<ValidationIssue> issues) {
        JsonNode schema = template == null ? null : ConfigJson.read(objectMapper, template.getSectionSchemaJson());
        JsonNode defined = schema == null ? null : schema.get("sections");
        if (defined == null || !defined.isArray()) {
            return;
        }
        for (JsonNode node : defined) {
            if (!node.path("required").asBoolean(false)) {
                continue;
            }
            String code = node.path("code").asText("");
            if (EmrDocuments.contentOf(sections, code).isBlank()) {
                String title = resolveSectionTitle(node, code);
                issues.add(issue(EmrRules.BLOCKING, "MISSING_REQUIRED_SECTION", code, "必填章节未填写：" + title));
            }
        }
    }

    private static String resolveSectionTitle(JsonNode node, String code) {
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

    private void checkAllergy(
            AllergyCheck allergy,
            List<Section> sections,
            List<EmrConflictEntity> existing,
            List<ValidationIssue> issues,
            List<Draft> drafts
    ) {
        if (allergy.unavailable()) {
            issues.add(issue(
                    EmrRules.WARNING,
                    "ALLERGY_SERVICE_UNAVAILABLE",
                    null,
                    "过敏服务暂不可用，不能按无过敏处理"
            ));
            return;
        }
        AllergyProfile profile = allergy.profile();
        if (profile == null || "UNKNOWN".equals(profile.allergyStatus())) {
            issues.add(issue(EmrRules.WARNING, "ALLERGY_UNKNOWN", null, "过敏状态未知，不能按无过敏处理"));
            return;
        }
        if (!"HAS_ALLERGY".equals(profile.allergyStatus())) {
            return;
        }
        List<AllergyItem> confirmed = confirmedItems(profile.items());
        if (confirmed.isEmpty()) {
            issues.add(issue(
                    EmrRules.WARNING,
                    "ALLERGY_PENDING_ONLY",
                    null,
                    "过敏档案仅存在待核或未确认项，不能作为已确认过敏事实处理"
            ));
            return;
        }
        String actual = actualFact(confirmed);
        String fix = suggestedFix(confirmed);
        for (Section section : sections) {
            String denial = denialIn(section.content());
            if (denial == null) {
                continue;
            }
            boolean closed = existing.stream().anyMatch(conflict ->
                    section.code().equals(conflict.getSectionCode()) && EmrRules.resolved(conflict.getResolved()));
            if (closed) {
                continue;
            }
            issues.add(issue(EmrRules.BLOCKING, "ALLERGY_CONFLICT", section.code(), "正文否认过敏，与患者过敏档案矛盾"));
            boolean pending = existing.stream().anyMatch(conflict ->
                    section.code().equals(conflict.getSectionCode()) && !EmrRules.resolved(conflict.getResolved()));
            if (!pending) {
                drafts.add(new Draft(section.code(), EmrRules.clip(denial, 500), actual, fix));
            }
        }
    }

    private static PatientAccessContext access(EmrRecordEntity record) {
        if (EmrRules.OUTPATIENT.equals(record.getEmrCategory())) {
            return new PatientAccessContext(
                    PatientAccessContext.PURPOSE_OUTPATIENT,
                    null,
                    null,
                    EmrRules.text(record.getRegistrationId())
            );
        }
        return new PatientAccessContext(
                PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                null,
                EmrRules.text(record.getEncounterId()),
                null
        );
    }

    private static String denialIn(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        for (Pattern pattern : DENIAL_PATTERNS) {
            Matcher matcher = pattern.matcher(content);
            if (matcher.find()) {
                return matcher.group();
            }
        }
        return null;
    }

    private static List<AllergyItem> confirmedItems(List<AllergyItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<AllergyItem> result = new ArrayList<>();
        for (AllergyItem item : items) {
            if (item != null && AllergyStatusText.isConfirmed(item.status())) {
                result.add(item);
            }
        }
        return result;
    }

    private static String actualFact(List<AllergyItem> items) {
        List<AllergyItem> confirmed = confirmedItems(items);
        if (confirmed.isEmpty()) {
            return EmrRules.clip("过敏档案标记为有过敏，但未返回已确认过敏原明细", 500);
        }
        List<String> parts = new ArrayList<>();
        for (AllergyItem item : confirmed) {
            String name = item.allergenName() == null ? "" : item.allergenName().trim();
            String reaction = item.reaction() == null ? "" : item.reaction().trim();
            if (name.isEmpty()) {
                continue;
            }
            parts.add(reaction.isEmpty() ? name : name + "，" + reaction);
        }
        if (parts.isEmpty()) {
            return EmrRules.clip("过敏档案标记为有过敏，但未返回已确认过敏原名称", 500);
        }
        return EmrRules.clip(String.join("；", parts), 500);
    }

    private static String suggestedFix(List<AllergyItem> items) {
        String fact = actualFact(items);
        if (fact.startsWith("过敏档案")) {
            return EmrRules.clip("请按过敏档案补充已确认的过敏原", 500);
        }
        return EmrRules.clip("对" + fact + "过敏", 500);
    }

    private static ValidationIssue issue(String severity, String code, String sectionCode, String message) {
        return new ValidationIssue(code, severity, sectionCode, null, message, EmrRules.BLOCKING.equals(severity));
    }
}
