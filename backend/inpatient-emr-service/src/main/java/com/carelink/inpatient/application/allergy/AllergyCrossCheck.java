package com.carelink.inpatient.application.allergy;

import java.util.List;
import java.util.Locale;

/**
 * 过敏交叉规则（校对拦截与 AI 预审共用，避免预审 HOLD、校对却放行）。
 *
 * <p>判定分两层：同名/包含命中（直接冲突），以及 β-内酰胺类交叉——
 * 青霉素类过敏原（青霉素/阿莫西林/氨苄西林等）与头孢菌素类、碳青霉烯类
 * 药品互为交叉，反之亦然。仅按药名关键词判定，不替代药师审核；
 * 严重程度分级由调用方处理（重度硬拦截，中轻度需确认理由）。</p>
 */
public final class AllergyCrossCheck {

    /** 青霉素类关键词（过敏原或药品名任一命中即归入该类）。 */
    private static final List<String> PENICILLINS = List.of(
            "青霉素", "阿莫西林", "羟氨苄", "氨苄西林", "哌拉西林", "苯唑西林",
            "氯唑西林", "双氯西林", "萘夫西林", "替卡西林", "美洛西林", "阿洛西林",
            "penicillin", "amoxicillin", "ampicillin", "piperacillin", "oxacillin");
    /** 头孢菌素类关键词。 */
    private static final List<String> CEPHALOSPORINS = List.of(
            "头孢", "cephalosporin", "cefazolin", "cefuroxime", "ceftriaxone",
            "cefotaxime", "ceftazidime", "cefepime", "cefaclor", "cefixime",
            "cefoperazone", "cefoxitin", "cefdinir", "cefpodoxime");
    /** 碳青霉烯类关键词（与青霉素/头孢同属 β-内酰胺，保守按交叉处理）。 */
    private static final List<String> CARBAPENEMS = List.of(
            "美罗培南", "亚胺培南", "厄他培南", "多尼培南", "比阿培南",
            "meropenem", "imipenem", "ertapenem");

    private AllergyCrossCheck() {
    }

    public enum Kind {
        /** 无冲突。 */
        NONE,
        /** 药名与过敏原同名/包含命中。 */
        DIRECT,
        /** β-内酰胺类交叉（青霉素类 ↔ 头孢/碳青霉烯类）。 */
        BETA_LACTAM_CROSS
    }

    /** 药品名（或编码）与过敏原是否冲突及冲突类型。 */
    public static Kind check(String drugName, String allergenName) {
        if (drugName == null || allergenName == null) {
            return Kind.NONE;
        }
        String drug = drugName.trim().toLowerCase(Locale.ROOT);
        String allergen = allergenName.trim().toLowerCase(Locale.ROOT);
        if (drug.isEmpty() || allergen.isEmpty()) {
            return Kind.NONE;
        }
        if (drug.contains(allergen) || allergen.contains(drug)) {
            return Kind.DIRECT;
        }
        if (betaLactamGroup(allergen) != null && betaLactamGroup(drug) != null) {
            return Kind.BETA_LACTAM_CROSS;
        }
        return Kind.NONE;
    }

    public static boolean conflicts(String drugName, String allergenName) {
        return check(drugName, allergenName) != Kind.NONE;
    }

    /** 是否重度（SEVERE/重度）；未分级不算重度，走警告确认路径。 */
    public static boolean isSevere(String severity) {
        if (severity == null) {
            return false;
        }
        String value = severity.trim().toUpperCase(Locale.ROOT);
        return value.equals("SEVERE") || value.contains("重度") || value.contains("严重");
    }

    /** 严重程度中文标签，未分级显式标注不冒充轻度。 */
    public static String severityLabel(String severity) {
        if (severity == null || severity.isBlank()) {
            return "未分级";
        }
        return switch (severity.trim().toUpperCase(Locale.ROOT)) {
            case "SEVERE" -> "重度";
            case "MODERATE" -> "中度";
            case "MILD" -> "轻度";
            case "UNKNOWN" -> "未分级";
            default -> severity.trim();
        };
    }

    private static String betaLactamGroup(String name) {
        if (containsAny(name, PENICILLINS)) {
            return "PENICILLIN";
        }
        if (containsAny(name, CEPHALOSPORINS)) {
            return "CEPHALOSPORIN";
        }
        if (containsAny(name, CARBAPENEMS)) {
            return "CARBAPENEM";
        }
        return null;
    }

    private static boolean containsAny(String name, List<String> keywords) {
        for (String keyword : keywords) {
            if (name.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
