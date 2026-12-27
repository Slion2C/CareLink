package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.JsonTextSupport;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.*;

/**
 * 临床只读渲染：住院患者信息、标签与文本编排（临床展示逻辑保留在此）。
 */
public final class AssistantClinicalFormatter {

    private AssistantClinicalFormatter() {
    }

    public static final Map<String, List<String>> QUESTION_SCOPES = AssistantToolDataSanitizer.QUESTION_SCOPES;
    public static final Set<String> INTERNAL_ID_KEYS = AssistantToolDataSanitizer.INTERNAL_ID_KEYS;

    public static String renderPatientInfo(Map<String, Object> data, Set<String> scopes) {
        boolean full = scopes == null || scopes.isEmpty();
        List<String> lines = new ArrayList<>();
        if (full) {
            lines.add("【患者信息】");
            lines.add("- 患者编号：" + firstNonBlank(textOf(data.get("patientId")), "未知"));
            lines.add("- 住院号：" + firstNonBlank(textOf(data.get("inpatientNo")), "未记录")
                    + "；在院状态：" + inpatientStatusText(textOf(data.get("status"))));
            lines.add("- 住院位置：" + locationText(data));
            lines.add("- 入院诊断：" + firstNonBlank(textOf(data.get("admissionDiagnosisName")), "未记录"));
            lines.add("- " + staffText(data));
            lines.add("- 护理级别：" + careLevelText(data));
            String age = textOf(data.get("age"));
            lines.add("- 性别：" + genderLabel(textOf(data.get("gender")))
                    + "；年龄：" + (age == null || age.isBlank() ? "未知" : age));
            lines.addAll(allergyLines(data));
            lines.add(vitalSignsLine(data));
            lines.add(progressLine(data));
            lines.add(medicationsLine(data));
            lines.add(diagnosticsLine(data));
            lines.add(criticalValuesLine(listOfMaps(mapOf(data.get("clinicalOverview")).get("criticalValues"))));
            return String.join("\n", lines);
        }
        lines.add(scopes.size() == 1 ? aspectTitle(scopes.iterator().next()) : "【患者信息】");
        // 按固定顺序渲染被问到的方面，避免整包转储
        for (String scope : List.of("location", "diagnosis", "staff", "care_level", "allergy",
                "vitals", "progress", "medications", "diagnostics", "critical")) {
            if (!scopes.contains(scope)) {
                continue;
            }
            switch (scope) {
                case "location" -> {
                    lines.add("- 住院位置：" + locationText(data));
                    lines.add("- 住院号：" + firstNonBlank(textOf(data.get("inpatientNo")), "未记录")
                            + "；在院状态：" + inpatientStatusText(textOf(data.get("status"))));
                }
                case "diagnosis" -> lines.add("- 入院诊断："
                        + firstNonBlank(textOf(data.get("admissionDiagnosisName")), "未记录"));
                case "staff" -> lines.add("- " + staffText(data));
                case "care_level" -> lines.add("- 护理级别：" + careLevelText(data));
                case "allergy" -> lines.addAll(allergyLines(data));
                case "vitals" -> lines.add(vitalSignsLine(data));
                case "progress" -> lines.add(progressLine(data));
                case "medications" -> lines.add(medicationsLine(data));
                case "diagnostics" -> lines.add(diagnosticsLine(data));
                case "critical" -> lines.add(criticalValuesLine(
                        listOfMaps(mapOf(data.get("clinicalOverview")).get("criticalValues"))));
                default -> { }
            }
        }
        return String.join("\n", lines);
    }

    public static String aspectTitle(String scope) {
        return switch (scope) {
            case "location" -> "【住院位置】";
            case "allergy" -> "【过敏信息】";
            case "vitals" -> "【生命体征】";
            case "diagnosis" -> "【入院诊断】";
            case "staff" -> "【主管医护】";
            case "medications" -> "【当前用药】";
            case "diagnostics" -> "【检验检查】";
            case "critical" -> "【危急值】";
            case "progress" -> "【病情变化】";
            case "care_level" -> "【护理级别】";
            default -> "【患者信息】";
        };
    }

    public static String staffText(Map<String, Object> data) {
        String doctor = firstNonBlank(textOf(data.get("attendingDoctorName")),
                textOf(data.get("attendingDoctorId")) == null ? "未分配" : "已分配");
        String nurse = firstNonBlank(textOf(data.get("primaryNurseName")),
                textOf(data.get("primaryNurseId")) == null ? "未分配" : "已分配");
        return "主管医生：" + doctor + "；责任护士：" + nurse;
    }

    public static AllergyStatusText.Conclusion allergyConclusion(Map<String, Object> data) {
        List<AllergyStatusText.Item> items = new ArrayList<>();
        for (Map<String, Object> item : listOfMaps(data.get("allergies"))) {
            items.add(new AllergyStatusText.Item(textOf(item.get("allergen")), textOf(item.get("status"))));
        }
        boolean degraded = Boolean.TRUE.equals(data.get("allergyDegraded"))
                || "true".equalsIgnoreCase(String.valueOf(data.get("allergyDegraded")));
        // 查询降级时状态不可信，强制未知待核实，绝不沿用可能残留的无过敏结论
        return AllergyStatusText.conclude(degraded ? "UNKNOWN" : textOf(data.get("allergyStatus")), items);
    }

    public static List<String> allergyLines(Map<String, Object> data) {
        AllergyStatusText.Conclusion conclusion = allergyConclusion(data);
        List<String> lines = new ArrayList<>();
        lines.add("- 过敏状态：" + conclusion.headline()
                + (Boolean.TRUE.equals(data.get("allergyDegraded")) ? "（过敏查询降级）" : ""));
        List<Map<String, Object>> allergies = listOfMaps(data.get("allergies"));
        List<Map<String, Object>> shown = allergies.stream()
                .filter(item -> AllergyStatusText.isConfirmed(textOf(item.get("status")))
                        || AllergyStatusText.isPending(textOf(item.get("status"))))
                .toList();
        if (shown.isEmpty()) {
            lines.add(switch (conclusion.state()) {
                case UNKNOWN_PENDING -> "- 过敏项：未记录/待核实（不能视为无过敏）";
                case VERIFIED_HAS_ALLERGY -> "- 过敏项：未返回过敏明细，请核实";
                case VERIFIED_NO_ALLERGY -> "- 过敏项：无";
            });
        } else {
            lines.add("- 过敏项：");
            for (Map<String, Object> item : shown) {
                String allergen = firstNonBlank(textOf(item.get("allergen")), "未提供过敏原");
                lines.add("  - " + allergen
                        + "（严重度：" + severityLabel(textOf(item.get("severity")))
                        + "；状态：" + allergyItemStatusLabel(textOf(item.get("status"))) + "）");
            }
        }
        return lines;
    }

    public static String allergyBlock(Map<String, Object> data) {
        return String.join("\n", allergyLines(data));
    }

    public static String extractAllergyBlock(String text) {
        if (text == null || !text.contains("- 过敏状态：")) {
            return null;
        }
        List<String> block = new ArrayList<>();
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (block.isEmpty()) {
                if (trimmed.startsWith("- 过敏状态：")) {
                    block.add(trimmed);
                }
            } else if (block.size() == 1) {
                if (trimmed.startsWith("- 过敏项")) {
                    block.add(trimmed);
                } else {
                    break;
                }
            } else if (block.get(1).equals("- 过敏项：") && line.startsWith("  - ")) {
                block.add(line);
            } else {
                break;
            }
        }
        return block.size() < 2 ? null : String.join("\n", block);
    }

    public static String enforceAllergyConclusion(String composed, String canonicalBlock,
                                                  List<String> allergenNames) {
        if (canonicalBlock == null || canonicalBlock.isBlank()) {
            return composed;
        }
        if (composed == null || composed.isBlank()) {
            return canonicalBlock;
        }
        if (composed.contains(canonicalBlock)) {
            return composed;
        }
        List<String> keptLines = new ArrayList<>();
        for (String line : composed.split("\n")) {
            String kept = stripAllergySegments(line, allergenNames);
            if (!kept.isBlank()) {
                keptLines.add(kept.trim());
            }
        }
        String kept = String.join("\n", keptLines).trim();
        return kept.isEmpty() ? canonicalBlock : kept + "\n" + canonicalBlock;
    }

    private static String stripAllergySegments(String line, List<String> allergenNames) {
        if (line == null || line.isBlank()) {
            return "";
        }
        String[] segments = line.split("(?<=[。；;])");
        List<String> kept = new ArrayList<>();
        for (String segment : segments) {
            String trimmed = segment.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            boolean allergySegment = trimmed.contains("过敏")
                    || (allergenNames != null && allergenNames.stream()
                            .anyMatch(name -> name != null && name.length() >= 2 && trimmed.contains(name)));
            if (!allergySegment) {
                kept.add(trimmed);
            }
        }
        return String.join("", kept);
    }

    public static String vitalSignsLine(Map<String, Object> data) {
        Map<String, Object> overview = mapOf(data.get("clinicalOverview"));
        Map<String, Object> vitalSigns = mapOf(overview.get("vitalSigns"));
        Object availableRaw = vitalSigns.get("available");
        boolean vitalAvailable = Boolean.TRUE.equals(availableRaw)
                || "true".equalsIgnoreCase(String.valueOf(availableRaw));
        String vitalText = textOf(vitalSigns.get("text"));
        StringBuilder line = new StringBuilder("- 生命体征：");
        if (vitalAvailable && vitalText != null) {
            line.append(vitalText);
            String recordTitle = textOf(vitalSigns.get("recordTitle"));
            String recordDate = textOf(vitalSigns.get("recordDate"));
            String note = textOf(vitalSigns.get("note"));
            if (recordTitle != null || recordDate != null || note != null) {
                line.append("（来源：");
                List<String> sourceParts = new ArrayList<>();
                if (recordTitle != null) sourceParts.add(recordTitle);
                if (recordDate != null) sourceParts.add(recordDate);
                line.append(String.join(" ", sourceParts));
                if (note != null) {
                    if (!sourceParts.isEmpty()) line.append("；");
                    line.append(note);
                }
                line.append("）");
            }
        } else {
            line.append("当前住院病历未记录生命体征/体格检查（非实时床旁监护）");
        }
        return line.toString();
    }

    public static String progressLine(Map<String, Object> data) {
        String progress = latestProgressText(mapOf(data.get("clinicalOverview")));
        return "- 病情变化：" + (progress == null || progress.isBlank() ? "暂无住院病程记录" : progress);
    }

    public static String medicationsLine(Map<String, Object> data) {
        List<Map<String, Object>> medications =
                listOfMaps(mapOf(data.get("clinicalOverview")).get("medications"));
        if (medications.isEmpty()) {
            return "- 当前用药：当前无执行中用药医嘱";
        }
        List<String> medParts = new ArrayList<>();
        for (Map<String, Object> med : medications) {
            String itemName = firstNonBlank(textOf(med.get("itemName")), "未命名药品");
            String dosage = textOf(med.get("dosage"));
            String dosageUnit = textOf(med.get("dosageUnit"));
            List<String> details = new ArrayList<>();
            if (dosage != null) {
                String normalizedDosage = dosage.toLowerCase(java.util.Locale.ROOT);
                String normalizedUnit = dosageUnit == null ? "" : dosageUnit.toLowerCase(java.util.Locale.ROOT);
                if (dosageUnit != null && !normalizedUnit.isEmpty() && !normalizedDosage.contains(normalizedUnit)) {
                    details.add(dosage + " " + dosageUnit);
                } else {
                    details.add(dosage);
                }
            }
            String frequency = frequencyLabel(textOf(med.get("frequencyCode")));
            if (frequency != null) details.add(frequency);
            String route = routeLabel(textOf(med.get("routeCode")));
            if (route != null) details.add(route);
            medParts.add(details.isEmpty() ? itemName : itemName + "（" + String.join("，", details) + "）");
        }
        return "- 当前用药：" + String.join("、", medParts);
    }

    public static String diagnosticsLine(Map<String, Object> data) {
        Map<String, Object> diagnostics = mapOf(mapOf(data.get("clinicalOverview")).get("diagnostics"));
        List<Map<String, Object>> labs = listOfMaps(diagnostics.get("labs"));
        List<Map<String, Object>> exams = listOfMaps(diagnostics.get("exams"));
        if (labs.isEmpty() && exams.isEmpty()) {
            return "- 检验检查：暂无检验检查结果";
        }
        StringBuilder line = new StringBuilder("- 检验检查：");
        if (!labs.isEmpty()) {
            List<String> labParts = new ArrayList<>();
            for (Map<String, Object> lab : labs) {
                labParts.add(diagnosticEntryText(lab, "未命名检验"));
            }
            line.append("检验：").append(String.join("、", labParts));
        }
        if (!exams.isEmpty()) {
            List<String> examParts = new ArrayList<>();
            for (Map<String, Object> exam : exams) {
                examParts.add(diagnosticEntryText(exam, "未命名检查"));
            }
            if (!labs.isEmpty()) line.append("；");
            line.append("检查：").append(String.join("、", examParts));
        }
        String note = textOf(diagnostics.get("note"));
        if (note != null) {
            line.append("；").append(note);
        }
        return line.toString();
    }

    public static String criticalValuesLine(List<Map<String, Object>> criticalValues) {
        if (criticalValues.isEmpty()) {
            return "- 危急值：暂无危急值记录";
        }
        List<String> alertParts = new ArrayList<>();
        for (Map<String, Object> alert : criticalValues) {
            String itemName = firstNonBlank(textOf(alert.get("itemName")), "未知危急项");
            String valueText = firstNonBlank(textOf(alert.get("valueText")), "未知结果");
            String refRange = textOf(alert.get("refRange"));
            StringBuilder part = new StringBuilder(itemName).append(' ').append(valueText).append("（");
            if (refRange != null) part.append("参考 ").append(refRange).append("；");
            part.append("来源：").append(sourceLabelText(textOf(alert.get("sourceType"))))
                    .append("；状态：").append(criticalStatusLabel(textOf(alert.get("status")))).append("）");
            alertParts.add(part.toString());
        }
        return "- 危急值：" + String.join("；", alertParts);
    }

    public static String diagnosticEntryText(Map<String, Object> entry, String fallbackName) {
        String itemName = firstNonBlank(textOf(entry.get("itemName")), fallbackName);
        String sourceLabel = sourceLabelText(textOf(entry.get("sourceLabel")));
        String verified = verifiedLabel(entry.get("verified"));
        return itemName + "（来源 " + sourceLabel + "，" + verified + "）";
    }

    public static String latestProgressText(Map<String, Object> overview) {
        Map<String, Object> latestRecord = mapOf(overview.get("latestRecord"));
        Map<String, Object> sections = mapOf(latestRecord.get("sections"));
        for (Map.Entry<String, Object> entry : sections.entrySet()) {
            String normalized = normalizeSectionKey(entry.getKey());
            if (normalized.contains("chiefcomplaint") || normalized.contains("presentillness")
                    || normalized.contains("主诉") || normalized.contains("病情变化")) {
                String text = textOf(entry.getValue());
                if (text != null) {
                    return text.length() > 220 ? text.substring(0, 220) + "…" : text;
                }
            }
        }
        List<Map<String, Object>> recent = listOfMaps(overview.get("recentRecords"));
        if (!recent.isEmpty()) {
            String summary = textOf(recent.get(0).get("summary"));
            if (summary != null) {
                return summary.length() > 220 ? summary.substring(0, 220) + "…" : summary;
            }
        }
        return null;
    }

    public static String normalizeSectionKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim().toLowerCase(java.util.Locale.ROOT)
                .replace("_", "").replace("-", "").replace(" ", "");
    }

    public static String careLevelText(Map<String, Object> data) {
        Map<String, Object> careLevel = mapOf(data.get("careLevel"));
        String levelName = firstNonBlank(textOf(careLevel.get("careLevelName")), "未记录");
        boolean assessed = Boolean.TRUE.equals(careLevel.get("assessed"))
                || "true".equalsIgnoreCase(String.valueOf(careLevel.get("assessed")));
        if (!assessed) {
            return levelName + "（未评估分期，为住院记录当前护理级别）" + pendingCareLevelText(careLevel);
        }
        List<String> details = new ArrayList<>();
        String stageLabel = textOf(careLevel.get("stageLabel"));
        if (stageLabel == null) {
            stageLabel = careStageLabel(textOf(careLevel.get("stage")));
        }
        if (stageLabel != null) {
            details.add("分期：" + stageLabel);
        }
        String effectiveDate = textOf(careLevel.get("effectiveDate"));
        if (effectiveDate != null) {
            details.add("生效日期：" + effectiveDate);
        }
        // 评估人只展示姓名，内部编号不进回答
        String assessor = textOf(careLevel.get("assessorName"));
        if (assessor != null) {
            details.add("评估人：" + assessor);
        }
        return (details.isEmpty() ? levelName : levelName + "（" + String.join("，", details) + "）")
                + pendingCareLevelText(careLevel);
    }

    public static String pendingCareLevelText(Map<String, Object> careLevel) {
        Map<String, Object> pending = mapOf(careLevel.get("pendingEffective"));
        if (pending.isEmpty()) {
            return "";
        }
        String pendingName = firstNonBlank(textOf(pending.get("careLevelName")), "护理级别");
        String effectiveDate = textOf(pending.get("effectiveDate"));
        String stageLabel = textOf(pending.get("stageLabel"));
        List<String> details = new ArrayList<>();
        if (stageLabel != null) {
            details.add("分期：" + stageLabel);
        }
        if (effectiveDate != null) {
            details.add("生效日期：" + effectiveDate);
        }
        details.add("尚未变更当前护理级别");
        return "；另有待生效评估：" + pendingName + "（" + String.join("，", details) + "）";
    }

    public static String careStageLabel(String stage) { return AssistantToolDataSanitizer.careStageLabel(stage); }

    public static String locationText(Map<String, Object> data) {
        String wardCode = textOf(data.get("wardCode"));
        String wardName = textOf(data.get("wardName"));
        String ward;
        if (wardCode == null && wardName == null) {
            ward = "未分配病区";
        } else if (wardCode != null && wardName != null) {
            ward = wardCode + " " + wardName;
        } else {
            ward = wardCode != null ? wardCode : wardName;
        }
        String roomNo = textOf(data.get("roomNo"));
        String room = roomNo == null ? "未分配房间" : roomNo + " 房";
        String bedCode = textOf(data.get("bedCode"));
        String bedStatus = textOf(data.get("bedStatus"));
        String bed;
        if (bedCode == null) {
            bed = "未分配床位";
        } else if (bedStatus == null) {
            bed = bedCode + " 床";
        } else {
            bed = bedCode + " 床（" + bedStatusLabel(bedStatus) + "）";
        }
        return ward + " / " + room + " / " + bed;
    }

    public static String renderEmrSummary(Map<String, Object> data) {
        List<Map<String, Object>> items = listOfMaps(data.get("items"));
        StringBuilder reply = new StringBuilder("【病历摘要】\n");
        if (items.isEmpty()) {
            reply.append("- 暂无可展示的病历摘要。\n");
        } else {
            for (Map<String, Object> item : items) {
                String date = firstNonBlank(textOf(item.get("recordDate")), "日期未知");
                String summary = textOf(item.get("summary"));
                if (summary == null) {
                    summary = "";
                }
                if (summary.length() > 220) {
                    summary = summary.substring(0, 220) + "…";
                }
                reply.append("- ").append(date).append(" | ")
                        .append(recordTypeLabel(textOf(item.get("recordType"))))
                        .append(" | ").append(recordStatusLabel(textOf(item.get("status"))))
                        .append("：").append(summary).append('\n');
            }
        }
        reply.append("仅展示脱敏摘要，完整内容请到电子病历页查看。");
        return reply.toString();
    }

    public static String renderActiveOrders(Map<String, Object> data) {
        List<Map<String, Object>> orders = listOfMaps(data.get("orders"));
        StringBuilder reply = new StringBuilder("【当前有效医嘱（仅执行中）】\n");
        if (orders.isEmpty()) {
            reply.append("- 当前没有执行中的有效医嘱。");
        } else {
            for (Map<String, Object> order : orders) {
                List<String> items = stringList(order.get("items"));
                Map<String, Object> plans = mapOf(order.get("executionPlans"));
                String total = firstNonBlank(textOf(plans.get("total")), "0");
                Map<String, Object> byStatus = mapOf(plans.get("byStatus"));
                reply.append("- ").append(orderTypeLabel(textOf(order.get("orderType"))))
                        .append("：项目：").append(items.isEmpty() ? "无" : String.join("、", items))
                        .append("；执行计划共 ").append(total).append(" 条");
                if (!byStatus.isEmpty()) {
                    List<String> statusParts = new ArrayList<>();
                    byStatus.forEach((status, count) ->
                            statusParts.add(executionStatusLabel(status) + " " + textOf(count) + " 条"));
                    reply.append("（").append(String.join("，", statusParts)).append("）");
                }
                reply.append('\n');
            }
        }
        return reply.toString().trim();
    }

    public static String renderDiagnostics(Map<String, Object> data, Set<String> scopes) {
        boolean onlyCritical = scopes != null && scopes.equals(Set.of("critical"));
        // 检验检查工具契约同时返回危急值：问检验检查带危急值，只问危急值才只答危急值
        List<Map<String, Object>> labs = listOfMaps(data.get("labs"));
        List<Map<String, Object>> exams = listOfMaps(data.get("exams"));
        StringBuilder reply = new StringBuilder(onlyCritical ? "【危急值】\n" : "【检验检查结果】\n");
        if (!onlyCritical) {
            if (labs.isEmpty() && exams.isEmpty()) {
                reply.append("- 暂无可展示的检验检查结果。\n");
            } else {
                for (Map<String, Object> lab : labs) {
                    reply.append("- 检验：").append(firstNonBlank(textOf(lab.get("itemName")), "未命名检验"))
                            .append("（来源：").append(sourceLabelText(textOf(lab.get("sourceLabel"))))
                            .append("；").append(verifiedLabel(lab.get("verified"))).append("）\n");
                }
                for (Map<String, Object> exam : exams) {
                    reply.append("- 检查：").append(firstNonBlank(textOf(exam.get("itemName")), "未命名检查"))
                            .append("（来源：").append(sourceLabelText(textOf(exam.get("sourceLabel"))))
                            .append("；").append(verifiedLabel(exam.get("verified"))).append("）\n");
                }
            }
            String note = textOf(data.get("note"));
            reply.append("风险提示：结果未标注为已核实，不能作为已确认检验结果。");
            if (note != null && !note.isBlank()) {
                reply.append("（").append(note).append("）");
            }
            reply.append('\n');
        }
        reply.append(criticalValuesLine(listOfMaps(data.get("criticalValues"))));
        return reply.toString().trim();
    }

    public static String chargeCategoryLines(
            com.carelink.inpatient.application.discharge.DischargeModels.AccountSummary account) {
        if (account.categories() == null || account.categories().isEmpty()) {
            return "- 暂无分类明细";
        }
        StringBuilder sb = new StringBuilder();
        for (var category : account.categories()) {
            // 分类标签缺失或误传英文编码时按分类编码映射中文，英文码不进回答
            String label = chargeCategoryLabel(category.category(), category.categoryLabel());
            if (!sb.isEmpty()) sb.append('\n');
            sb.append("- ").append(label).append("：").append(money(category.amount()))
                    .append("（").append(category.count()).append(" 项）");
        }
        return sb.toString();
    }

    public static String chargeAspect(String aspect, String message) {
        if (aspect != null && Set.of("total", "self_pay", "reimbursable", "pending", "categories")
                .contains(aspect)) {
            return aspect;
        }
        if (message == null) return null;
        Map<String, List<String>> scopes = Map.of(
                "self_pay", List.of("自付", "自费", "自己付", "个人支付", "个人承担"),
                "reimbursable", List.of("报销", "能报", "统筹"),
                "pending", List.of("待确认", "待拆分", "未确认"),
                "categories", List.of("分类", "类别", "构成", "各项"),
                "total", List.of("总额", "总费用", "一共", "总共", "合计"));
        List<String> matched = new ArrayList<>();
        scopes.forEach((scope, keywords) -> {
            if (keywords.stream().anyMatch(message::contains)) matched.add(scope);
        });
        return matched.size() == 1 ? matched.get(0) : null;
    }

    public static Set<String> questionScopes(String message) { return AssistantToolDataSanitizer.questionScopes(message); }
    public static Map<String, Object> scopeToolData(Map<String, Object> data, Set<String> scopes) { return AssistantToolDataSanitizer.scopeToolData(data, scopes); }
    public static void copyKeys(Map<String, Object> from, Map<String, Object> to, String... keys) { AssistantToolDataSanitizer.copyKeys(from, to, keys); }
    public static Object sanitizeToolData(Object value) { return AssistantToolDataSanitizer.sanitizeToolData(value); }
    public static Object sanitizeValue(String key, Object value) { return AssistantToolDataSanitizer.sanitizeValue(key, value); }
    public static String sanitizeText(String key, String text) { return AssistantToolDataSanitizer.sanitizeText(key, text); }
    public static String genericStatusLabel(String status) { return AssistantToolDataSanitizer.genericStatusLabel(status); }
    public static boolean leaksInternalCode(String composed, Map<String, Object> data) { return AssistantToolDataSanitizer.leaksInternalCode(composed, data); }
    public static void collectInternalIds(Object value, List<String> into) { AssistantToolDataSanitizer.collectInternalIds(value, into); }
    public static Map<String, Object> mapOf(Object value) { return AssistantToolDataSanitizer.mapOf(value); }
    public static List<Map<String, Object>> listOfMaps(Object value) { return AssistantToolDataSanitizer.listOfMaps(value); }
    public static List<String> stringList(Object value) { return AssistantToolDataSanitizer.stringList(value); }
    public static String textOf(Object value) { return AssistantToolDataSanitizer.textOf(value); }
    public static String firstNonBlank(String value, String fallback) { return AssistantToolDataSanitizer.firstNonBlank(value, fallback); }
    public static boolean containsChinese(String text) { return AssistantToolDataSanitizer.containsChinese(text); }
    public static String codeLabel(String raw, Map<String, String> labels, String fallback) { return AssistantToolDataSanitizer.codeLabel(raw, labels, fallback); }
    public static String genderLabel(String gender) { return AssistantToolDataSanitizer.genderLabel(gender); }
    public static String inpatientStatusText(String status) { return AssistantToolDataSanitizer.inpatientStatusText(status); }
    public static String bedStatusLabel(String status) { return AssistantToolDataSanitizer.bedStatusLabel(status); }
    public static String severityLabel(String severity) { return AssistantToolDataSanitizer.severityLabel(severity); }
    public static String allergyStatusLabel(String status) { return AssistantToolDataSanitizer.allergyStatusLabel(status); }
    public static String allergyItemStatusLabel(String status) { return AssistantToolDataSanitizer.allergyItemStatusLabel(status); }
    public static String criticalStatusLabel(String status) { return AssistantToolDataSanitizer.criticalStatusLabel(status); }
    public static String recordTypeLabel(String recordType) { return AssistantToolDataSanitizer.recordTypeLabel(recordType); }
    public static String recordStatusLabel(String status) { return AssistantToolDataSanitizer.recordStatusLabel(status); }
    public static String orderTypeLabel(String orderType) { return AssistantToolDataSanitizer.orderTypeLabel(orderType); }
    public static String executionStatusLabel(String status) { return AssistantToolDataSanitizer.executionStatusLabel(status); }
    public static String frequencyLabel(String frequency) { return AssistantToolDataSanitizer.frequencyLabel(frequency); }
    public static String routeLabel(String route) { return AssistantToolDataSanitizer.routeLabel(route); }
    public static String sourceLabelText(String source) { return AssistantToolDataSanitizer.sourceLabelText(source); }
    public static String chargeCategoryLabel(String category, String categoryLabel) { return AssistantToolDataSanitizer.chargeCategoryLabel(category, categoryLabel); }
    public static String verifiedLabel(Object verified) { return AssistantToolDataSanitizer.verifiedLabel(verified); }
    public static String argText(JsonNode args, String key) { return AssistantToolDataSanitizer.argText(args, key); }
    public static String patientNotFoundReply(String patientName) { return AssistantToolDataSanitizer.patientNotFoundReply(patientName); }
    public static String pagePath(String page) { return AssistantToolDataSanitizer.pagePath(page); }
    public static String summarizeArgs(JsonNode args) { return AssistantToolDataSanitizer.summarizeArgs(args); }
    public static String summarizeText(String text) { return AssistantToolDataSanitizer.summarizeText(text); }
    public static String selectedEncounterId(AssistantChatService.ChatRequest request) { return AssistantToolDataSanitizer.selectedEncounterId(request); }
    public static boolean containsAny(String text, String... keywords) { return AssistantToolDataSanitizer.containsAny(text, keywords); }
    public static String jsonText(Object value) { return AssistantToolDataSanitizer.jsonText(value); }
    public static String structuredModelText(JsonNode output) { return AssistantToolDataSanitizer.structuredModelText(output); }
    public static int estimateTokens(String text) { return AssistantToolDataSanitizer.estimateTokens(text); }
    public static String money(java.math.BigDecimal amount) { return AssistantToolDataSanitizer.money(amount); }
    public static String insuranceTypeLabel(String insuranceType) { return AssistantToolDataSanitizer.insuranceTypeLabel(insuranceType); }
}
