package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.*;

/** 临床只读渲染、脱敏与中文标签纯函数（由 AssistantChatService 拆分，零逻辑变更）。 */
public final class AssistantClinicalFormatter {

    private AssistantClinicalFormatter() {
    }

    public static final Map<String, List<String>> QUESTION_SCOPES = Map.ofEntries(
            Map.entry("location", List.of("床", "病区", "病房", "住哪", "位置", "房间")),
            Map.entry("allergy", List.of("过敏")),
            Map.entry("vitals", List.of("体温", "血压", "心率", "脉搏", "呼吸", "血氧", "生命体征", "体征")),
            Map.entry("diagnosis", List.of("诊断", "什么病", "病名")),
            Map.entry("staff", List.of("主管医生", "管床", "责任护士", "谁负责")),
            Map.entry("medications", List.of("用药", "吃什么药", "药物")),
            Map.entry("diagnostics", List.of("检验", "检查", "化验", "报告")),
            Map.entry("critical", List.of("危急值")),
            Map.entry("progress", List.of("病情变化", "病程", "最近怎么样", "恢复")),
            Map.entry("care_level", List.of("护理级别", "护理分期", "分期"))
    );

    public static final Set<String> INTERNAL_ID_KEYS = Set.of(
            "encounterId", "departmentId", "wardId", "roomId", "bedId",
            "attendingDoctorId", "primaryNurseId", "careLevelId", "assessorId",
            "recordId", "orderId", "alertNo");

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

    /**
     * 过敏三态结论（唯一来源 {@link AllergyStatusText#conclude}）：
     * 状态码与明细不一致时以明细为准，与既往史过敏工具共用同一判定，
     * 避免 patient_info 说无过敏、过敏工具说待核实的口径打架。
     */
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

    /** 过敏段原文（工具结论），模型二次组织后逐字拼接/校验用。 */
    public static String allergyBlock(Map<String, Object> data) {
        return String.join("\n", allergyLines(data));
    }

    /** 从一段工具回复中抽出过敏段原文（过敏状态行 + 随后的过敏项行），无则 null。 */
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

    /**
     * 模型二次组织回答的过敏后校验：过敏结论不得被模型改写。
     * 已逐字包含过敏段原文则原样保留；否则剔除模型自写的过敏相关句段，
     * 再把工具过敏段原文拼回末尾。剔除后为空时只返回过敏段原文。
     */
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

    /** 剔除一行中提及过敏/过敏原的句段（按中文句读切分），其余内容保留。 */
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

    public static String careStageLabel(String stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "EARLY" -> "初期";
            case "PROGRESSIVE" -> "进展期";
            case "LATE" -> "晚期";
            default -> null;
        };
    }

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

    public static String money(java.math.BigDecimal amount) {
        java.math.BigDecimal value = amount == null ? java.math.BigDecimal.ZERO : amount;
        return "¥" + value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    public static String insuranceTypeLabel(String insuranceType) {
        if (insuranceType == null) return "未知";
        return switch (insuranceType.trim()) {
            case "EMPLOYEE_MI" -> "职工医保";
            case "RESIDENT_MI" -> "居民医保";
            case "SELF_PAY" -> "自费";
            case "COMMERCIAL" -> "商业保险";
            case "CROSS_PROVINCE" -> "异地医保";
            default -> "未知";
        };
    }

    public static Set<String> questionScopes(String message) {
        if (message == null) return Set.of();
        // 概览类提问要全量
        if (message.contains("概览") || message.contains("全部") || message.contains("基本信息")
                || message.contains("患者信息") || message.contains("情况怎么样") || message.contains("严重")) {
            return Set.of();
        }
        Set<String> scopes = new java.util.LinkedHashSet<>();
        QUESTION_SCOPES.forEach((scope, keywords) -> {
            if (keywords.stream().anyMatch(message::contains)) scopes.add(scope);
        });
        return scopes;
    }

    public static Map<String, Object> scopeToolData(Map<String, Object> data, Set<String> scopes) {
        if (scopes.isEmpty() || data == null) return data;
        Map<String, Object> scoped = new LinkedHashMap<>();
        Map<String, Object> overview = mapOf(data.get("clinicalOverview"));
        Map<String, Object> scopedOverview = new LinkedHashMap<>();
        for (String scope : scopes) {
            switch (scope) {
                case "location" -> copyKeys(data, scoped, "wardCode", "wardName", "roomNo", "bedCode", "bedStatus",
                        "departmentId", "inpatientNo", "status");
                case "allergy" -> copyKeys(data, scoped, "allergyStatus", "allergies", "allergyDegraded",
                        "allergyConclusion");
                case "diagnosis" -> copyKeys(data, scoped, "admissionDiagnosisName", "admissionDiagnosisCode");
                case "staff" -> copyKeys(data, scoped, "attendingDoctorName", "primaryNurseName",
                        "attendingDoctorId", "primaryNurseId");
                case "vitals" -> copyKeys(overview, scopedOverview, "vitalSigns");
                case "medications" -> copyKeys(overview, scopedOverview, "medications", "activeOrders");
                case "diagnostics" -> copyKeys(overview, scopedOverview, "diagnostics");
                case "critical" -> copyKeys(overview, scopedOverview, "criticalValues");
                case "progress" -> copyKeys(overview, scopedOverview, "latestRecord", "recentRecords");
                case "care_level" -> copyKeys(data, scoped, "careLevel");
                default -> { }
            }
        }
        if (!scopedOverview.isEmpty()) scoped.put("clinicalOverview", scopedOverview);
        // 工具本身已是单主题（病历/医嘱/检验）时 scoped 为空则保留原数据
        return scoped.isEmpty() ? data : scoped;
    }

    public static void copyKeys(Map<String, Object> from, Map<String, Object> to, String... keys) {
        for (String key : keys) {
            if (from.containsKey(key)) to.put(key, from.get(key));
        }
    }

    public static Object sanitizeToolData(Object value) {
        return sanitizeValue(null, value);
    }

    public static Object sanitizeValue(String key, Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String entryKey = String.valueOf(entry.getKey());
                if (INTERNAL_ID_KEYS.contains(entryKey)) {
                    continue;
                }
                if ("byStatus".equals(entryKey) && entry.getValue() instanceof Map<?, ?> byStatus) {
                    Map<String, Object> labelled = new LinkedHashMap<>();
                    byStatus.forEach((status, count) ->
                            labelled.put(executionStatusLabel(String.valueOf(status)), count));
                    copy.put(entryKey, labelled);
                    continue;
                }
                copy.put(entryKey, sanitizeValue(entryKey, entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            for (Object item : list) {
                copy.add(sanitizeValue(key, item));
            }
            return copy;
        }
        if (value instanceof String text) {
            return sanitizeText(key, text);
        }
        return value;
    }

    public static String sanitizeText(String key, String text) {
        if (text == null || text.isBlank() || key == null) {
            return text;
        }
        String labelled = switch (key) {
            case "allergyStatus" -> allergyStatusLabel(text);
            case "bedStatus" -> bedStatusLabel(text);
            case "severity" -> severityLabel(text);
            case "stage" -> firstNonBlank(careStageLabel(text), "未知分期");
            case "sourceType", "sourceLabel", "source" -> sourceLabelText(text);
            case "orderType" -> orderTypeLabel(text);
            case "frequencyCode" -> firstNonBlank(frequencyLabel(text), "未知频次");
            case "routeCode" -> firstNonBlank(routeLabel(text), "未知途径");
            case "recordType" -> recordTypeLabel(text);
            case "gender" -> genderLabel(text);
            case "status" -> genericStatusLabel(text);
            default -> null;
        };
        if (labelled != null) {
            return labelled;
        }
        // 未知字段的纯英文状态码（全大写下划线）不喂模型，兜底中文
        return text.matches("[A-Z][A-Z0-9_]{2,}") ? "未知状态" : text;
    }

    public static String genericStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "未知";
        }
        String raw = status.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (raw) {
            case "IN_HOSPITAL", "PRE_ADMISSION", "PENDING_DISCHARGE", "DISCHARGED", "ADMITTED" ->
                    inpatientStatusText(raw);
            case "UNACKED", "ACKED", "ESCALATED" -> criticalStatusLabel(raw);
            case "DRAFT", "RESIDENT_DRAFT", "PENDING_SIGN", "SIGNED", "ARCHIVED",
                    "RETURNED", "RETURNED_QC", "VOID" -> recordStatusLabel(raw);
            case "CONFIRMED", "ACTIVE", "PENDING", "EXCLUDED" -> allergyItemStatusLabel(raw);
            default -> containsChinese(status) ? status.trim() : "未知状态";
        };
    }

    public static boolean leaksInternalCode(String composed, Map<String, Object> data) {
        if (composed.matches("(?s).*\\b(IN_HOSPITAL|PRE_ADMISSION|PENDING_DISCHARGE|HAS_ALLERGY|NONE_KNOWN|"
                + "UNACKED|ACKED|OCCUPIED|PROTOTYPE_SAMPLE|PENDING_SIGN|RETURNED_QC|EMR_PHYSICAL_EXAM)\\b.*")) {
            return true;
        }
        List<String> internalIds = new ArrayList<>();
        collectInternalIds(data, internalIds);
        return internalIds.stream().anyMatch(composed::contains);
    }

    public static void collectInternalIds(Object value, List<String> into) {
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> {
                if (INTERNAL_ID_KEYS.contains(String.valueOf(key)) && item != null) {
                    String text = String.valueOf(item).trim();
                    if (text.length() >= 4) {
                        into.add(text);
                    }
                } else {
                    collectInternalIds(item, into);
                }
            });
        } else if (value instanceof List<?> list) {
            list.forEach(item -> collectInternalIds(item, into));
        }
    }

    public static Map<String, Object> mapOf(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    }

    public static List<Map<String, Object>> listOfMaps(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (value instanceof List<?> raw) {
            for (Object item : raw) {
                if (item instanceof Map<?, ?> map) {
                    result.add(mapOf(map));
                }
            }
        }
        return result;
    }

    public static List<String> stringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> raw) {
            for (Object item : raw) {
                if (item != null) {
                    result.add(String.valueOf(item));
                }
            }
        }
        return result;
    }

    public static String textOf(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "null".equalsIgnoreCase(text) ? null : text;
    }

    public static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    public static boolean containsChinese(String text) {
        return text != null && text.chars().anyMatch(ch -> ch >= 0x4E00 && ch <= 0x9FFF);
    }

    public static String codeLabel(String raw, Map<String, String> labels, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String label = labels.get(raw.trim().toUpperCase(java.util.Locale.ROOT));
        if (label != null) {
            return label;
        }
        return containsChinese(raw) ? raw.trim() : fallback;
    }

    public static String genderLabel(String gender) {
        if (gender == null || gender.isBlank()) {
            return "未知";
        }
        return switch (gender.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "M", "MALE", "男" -> "男";
            case "F", "FEMALE", "女" -> "女";
            default -> containsChinese(gender) ? gender.trim() : "未知";
        };
    }

    public static String inpatientStatusText(String status) {
        return codeLabel(status, Map.of(
                "IN_HOSPITAL", "在院",
                "PRE_ADMISSION", "预住院",
                "PENDING_DISCHARGE", "待出院",
                "DISCHARGED", "已出院",
                "ADMITTED", "已入院",
                "CANCELLED", "已取消"), "未知");
    }

    public static String bedStatusLabel(String status) {
        return codeLabel(status, Map.of(
                "OCCUPIED", "已占用",
                "AVAILABLE", "空闲",
                "FREE", "空闲",
                "CLEANING", "清洁中",
                "MAINTENANCE", "维护中",
                "DISABLED", "停用",
                "RESERVED", "已预约",
                "LOCKED", "已锁定"), "未知状态");
    }

    public static String severityLabel(String severity) {
        return codeLabel(severity, Map.of(
                "SEVERE", "重度",
                "MODERATE", "中度",
                "MILD", "轻度",
                "CRITICAL", "危重",
                "SERIOUS", "较重",
                "STABLE", "平稳"), "未知");
    }

    /** 仅状态码时的三态口径（与 {@link AllergyStatusText#headline} 同一措辞）；有明细时须用 allergyConclusion。 */
    public static String allergyStatusLabel(String status) {
        if (status != null && containsChinese(status)) {
            return status.trim();
        }
        return AllergyStatusText.conclude(status, List.of()).headline();
    }

    public static String allergyItemStatusLabel(String status) {
        return codeLabel(status, Map.of(
                "CONFIRMED", "已确认",
                "ACTIVE", "已确认",
                "PENDING", "待核实",
                "UNCONFIRMED", "待确认",
                "EXCLUDED", "已排除"), "未知");
    }

    public static String criticalStatusLabel(String status) {
        return codeLabel(status, Map.of(
                "UNACKED", "未签收",
                "ACKED", "已签收",
                "PENDING", "待处理",
                "CLOSED", "已关闭",
                "ESCALATED", "已升级",
                "HANDLED", "已处理"), "未知状态");
    }

    public static String recordTypeLabel(String recordType) {
        return codeLabel(recordType, Map.ofEntries(
                Map.entry("ADMISSION", "入院记录"),
                Map.entry("FIRST_COURSE", "首次病程记录"),
                Map.entry("DAILY_COURSE", "日常病程记录"),
                Map.entry("WARD_ROUND", "查房记录"),
                Map.entry("RESCUE", "抢救记录"),
                Map.entry("DISCHARGE", "出院记录"),
                Map.entry("SUMMARY", "病历摘要"),
                Map.entry("OUTPATIENT", "门诊病历"),
                Map.entry("INPATIENT", "住院病历"),
                Map.entry("PROFILE", "患者档案"),
                Map.entry("OPERATION", "手术记录"),
                Map.entry("CONSULTATION", "会诊记录")), "未知类型");
    }

    public static String recordStatusLabel(String status) {
        return codeLabel(status, Map.ofEntries(
                Map.entry("DRAFT", "草稿"),
                Map.entry("RESIDENT_DRAFT", "住院医师草稿"),
                Map.entry("PENDING_SIGN", "待签名"),
                Map.entry("SIGNED", "已签名"),
                Map.entry("ARCHIVED", "已归档"),
                Map.entry("RETURNED", "已退回"),
                Map.entry("RETURNED_QC", "质控退回"),
                Map.entry("VOID", "已作废"),
                Map.entry("SUBMITTED", "已提交")), "未知状态");
    }

    public static String orderTypeLabel(String orderType) {
        return codeLabel(orderType, Map.of(
                "LONG", "长期医嘱",
                "TEMPORARY", "临时医嘱",
                "TEMP", "临时医嘱",
                "STAT", "即刻医嘱"), "未知类型医嘱");
    }

    public static String executionStatusLabel(String status) {
        return codeLabel(status, Map.ofEntries(
                Map.entry("PENDING", "待执行"),
                Map.entry("ASSIGNED", "待执行"),
                Map.entry("IN_PROGRESS", "执行中"),
                Map.entry("COMPLETED", "已完成"),
                Map.entry("EXECUTED", "已执行"),
                Map.entry("SKIPPED", "已跳过"),
                Map.entry("CANCELLED", "已取消"),
                Map.entry("DELAYED", "已延迟"),
                Map.entry("TASK_CREATED", "已生成任务"),
                Map.entry("PARTIAL", "部分完成"),
                Map.entry("PATIENT_REFUSED", "患者拒绝"),
                Map.entry("STOPPED", "已停止")), "未知状态");
    }

    public static String frequencyLabel(String frequency) {
        if (frequency == null || frequency.isBlank()) {
            return null;
        }
        String label = Map.ofEntries(
                Map.entry("QD", "每日一次"),
                Map.entry("BID", "每日两次"),
                Map.entry("TID", "每日三次"),
                Map.entry("QID", "每日四次"),
                Map.entry("QOD", "隔日一次"),
                Map.entry("Q4H", "每4小时一次"),
                Map.entry("Q6H", "每6小时一次"),
                Map.entry("Q8H", "每8小时一次"),
                Map.entry("Q12H", "每12小时一次"),
                Map.entry("QN", "每晚一次"),
                Map.entry("ONCE", "仅一次"),
                Map.entry("DAILY", "每日一次"))
                .get(frequency.trim().toUpperCase(java.util.Locale.ROOT));
        if (label != null) {
            return label;
        }
        return containsChinese(frequency) ? frequency.trim() : null;
    }

    public static String routeLabel(String route) {
        if (route == null || route.isBlank()) {
            return null;
        }
        String label = Map.ofEntries(
                Map.entry("PO", "口服"),
                Map.entry("IV", "静脉给药"),
                Map.entry("IM", "肌肉注射"),
                Map.entry("SC", "皮下注射"),
                Map.entry("ID", "皮内注射"),
                Map.entry("INH", "吸入"),
                Map.entry("TOPICAL", "外用"))
                .get(route.trim().toUpperCase(java.util.Locale.ROOT));
        if (label != null) {
            return label;
        }
        return containsChinese(route) ? route.trim() : null;
    }

    public static String sourceLabelText(String source) {
        return codeLabel(source, Map.ofEntries(
                Map.entry("PROTOTYPE_SAMPLE", "演示样本"),
                Map.entry("LAB", "检验"),
                Map.entry("EXAM", "检查"),
                Map.entry("EMR", "病历"),
                Map.entry("EMR_PHYSICAL_EXAM", "病历体格检查"),
                Map.entry("MANUAL", "手工录入"),
                Map.entry("IMPORTED", "导入"),
                Map.entry("EXTERNAL", "外部系统"),
                Map.entry("LOCAL", "本院系统"),
                Map.entry("LIS", "检验系统"),
                Map.entry("PACS", "影像系统")), "未知来源");
    }

    public static String chargeCategoryLabel(String category, String categoryLabel) {
        if (categoryLabel != null && containsChinese(categoryLabel)) {
            return categoryLabel.trim();
        }
        String code = category != null && !category.isBlank() ? category : categoryLabel;
        return codeLabel(code, Map.ofEntries(
                Map.entry("BED", "床位费"),
                Map.entry("BED_DAILY", "床位费"),
                Map.entry("NURSING", "护理费"),
                Map.entry("NURSING_DAILY", "护理费"),
                Map.entry("DRUG", "药品费"),
                Map.entry("EXAM", "检查费"),
                Map.entry("LAB", "检验费"),
                Map.entry("ORDER_ITEM", "医嘱项目费"),
                Map.entry("TREATMENT", "治疗费"),
                Map.entry("CONSULT", "会诊费"),
                Map.entry("CONSULTATION", "诊查费"),
                Map.entry("SURGERY", "手术费"),
                Map.entry("ANESTHESIA", "麻醉费"),
                Map.entry("MATERIAL", "材料费"),
                Map.entry("BLOOD", "输血费"),
                Map.entry("OXYGEN", "吸氧费"),
                Map.entry("REHAB", "康复费"),
                Map.entry("REHABILITATION", "康复费"),
                Map.entry("TCM", "中药费"),
                Map.entry("OTHER", "其他费用")), "其他费用");
    }

    public static String verifiedLabel(Object verified) {
        boolean checked = verified instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(verified));
        return checked ? "已核实" : "未核实";
    }

    public static String argText(JsonNode args, String key) {
        if (args == null) return null;
        JsonNode node = args.path(key);
        String text = node.isMissingNode() || node.isNull() ? null : node.asText("").trim();
        return text == null || text.isEmpty() ? null : text;
    }

    public static String patientNotFoundReply(String patientName) {
        return "未找到你有权访问的患者「" + patientName + "」，请确认姓名/患者编号/住院号，或询问“我有哪些患者”。";
    }

    public static String pagePath(String page) {
        if (page == null) return null;
        return switch (page) {
            case "orders" -> "/orders";
            case "beds" -> "/beds";
            case "emr" -> "/emr";
            case "nursing" -> "/nursing";
            case "handover" -> "/handover";
            case "discharge" -> "/discharge";
            case "qc" -> "/qc";
            case "admissions" -> "/admissions";
            case "consultation", "consultations" -> "/consultations";
            case "outpatient" -> "/outpatient";
            case "config" -> "/config";
            case "profile" -> "/profile";
            case "home" -> "/";
            default -> null;
        };
    }

    public static String summarizeArgs(JsonNode args) {
        if (args == null || args.isEmpty()) return "";
        List<String> parts = new ArrayList<>();
        args.fields().forEachRemaining(entry -> {
            String value = entry.getValue().asText("");
            if (!value.isBlank()) parts.add(entry.getKey() + "=" + (value.length() > 30 ? value.substring(0, 30) + "…" : value));
        });
        return String.join("，", parts);
    }

    public static String summarizeText(String text) {
        if (text == null) return "";
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() > 80 ? flat.substring(0, 80) + "…" : flat;
    }

    public static String selectedEncounterId(AssistantChatService.ChatRequest request) {
        if (request == null || request.encounterId() == null || request.encounterId().isBlank()) {
            return null;
        }
        return request.encounterId().trim();
    }

    public static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) return true;
        }
        return false;
    }

    public static String jsonText(Object value) {
        if (value == null) return "{}";
        String text = value instanceof byte[] bytes
                ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                : String.valueOf(value);
        // H2 JSON 列可能返回被引号包裹转义的字符串
        if (text.length() > 1 && text.startsWith("\"") && text.endsWith("\"")) {
            try {
                return new ObjectMapper().readValue(text, String.class);
            } catch (Exception ignored) {
            }
        }
        return text;
    }

    public static String structuredModelText(JsonNode output) {
        if (output == null || output.isNull()) {
            return "";
        }
        for (String field : List.of("reply", "message", "content", "text", "explanation")) {
            String value = output.path(field).asText("");
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        double tokens = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                tokens += 0.7;
            } else if (Character.isDigit(c)) {
                tokens += 0.5;
            } else if (Character.isLetter(c) || c == ' ') {
                tokens += 0.25;
            } else {
                tokens += 0.5;
            }
        }
        return (int) Math.ceil(tokens * 1.1) + 1;
    }
}
