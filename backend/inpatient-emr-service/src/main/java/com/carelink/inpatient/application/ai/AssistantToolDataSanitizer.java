package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.allergy.AllergyStatusText;
import com.carelink.inpatient.application.common.JsonTextSupport;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.*;

public final class AssistantToolDataSanitizer {

    private AssistantToolDataSanitizer() {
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
        return JsonTextSupport.unwrapJsonText(value);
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
}
