package com.carelink.inpatient.application.allergy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 过敏明细状态语义：仅 CONFIRMED（及历史测试桩 ACTIVE）可作为已确认过敏事实；
 * PENDING 必须显式标注“待核”，避免在 EMR、SBAR 与 AI 上下文中混写为已确认。
 *
 * <p>过敏结论三态的唯一来源函数是 {@link #conclude(String, List)}：
 * patient_info、既往史过敏事实收集等所有面向用户/模型的过敏结论都必须经它判定，
 * 不得只看档案状态码——状态码与明细不一致时以明细事实为准：
 * 有已确认明细 → 已核实有过敏；无已确认但有待核明细 → 未知待核实
 * （哪怕档案标 NONE_KNOWN/HAS_ALLERGY）；档案标 HAS_ALLERGY 且无任何明细 →
 * 已核实有过敏（明细未返回）；档案标 NONE_KNOWN 且无待核/已确认明细 →
 * 已核实无过敏；其余（UNKNOWN/空/未知码/查询降级）→ 未知待核实，绝不视为无过敏。
 */
public final class AllergyStatusText {

    private AllergyStatusText() {
    }

    /** 过敏结论三态。 */
    public enum ConclusionState {
        /** 已核实有过敏。 */
        VERIFIED_HAS_ALLERGY,
        /** 已核实无过敏。 */
        VERIFIED_NO_ALLERGY,
        /** 未知待核实（不能视为无过敏）。 */
        UNKNOWN_PENDING
    }

    /** 一条过敏明细的最小判定输入（过敏原 + 明细状态）。 */
    public record Item(String allergen, String status) {
    }

    /**
     * 三态结论：state 为判定结果，headline 为统一中文口径，
     * confirmedAllergens/pendingAllergens 为按明细状态拆分的过敏原名单。
     */
    public record Conclusion(ConclusionState state, String headline,
                             List<String> confirmedAllergens, List<String> pendingAllergens) {

        /** 回映射为档案状态码口径（HAS_ALLERGY/NONE_KNOWN/UNKNOWN），供既有安全校验复用。 */
        public String statusCode() {
            return switch (state) {
                case VERIFIED_HAS_ALLERGY -> "HAS_ALLERGY";
                case VERIFIED_NO_ALLERGY -> "NONE_KNOWN";
                case UNKNOWN_PENDING -> "UNKNOWN";
            };
        }
    }

    /** 三态统一判定：档案状态码 + 明细 → 唯一结论。 */
    public static Conclusion conclude(String profileStatus, List<Item> items) {
        List<String> confirmed = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        if (items != null) {
            for (Item item : items) {
                if (item == null || item.allergen() == null || item.allergen().isBlank()) {
                    continue;
                }
                String allergen = item.allergen().trim();
                if (isConfirmed(item.status())) {
                    if (!confirmed.contains(allergen)) {
                        confirmed.add(allergen);
                    }
                } else if (isPending(item.status()) && !pending.contains(allergen)) {
                    pending.add(allergen);
                }
            }
        }
        String status = profileStatus == null ? "" : profileStatus.trim().toUpperCase(Locale.ROOT);
        ConclusionState state;
        if (!confirmed.isEmpty()) {
            state = ConclusionState.VERIFIED_HAS_ALLERGY;
        } else if (!pending.isEmpty()) {
            state = ConclusionState.UNKNOWN_PENDING;
        } else if ("HAS_ALLERGY".equals(status)) {
            state = ConclusionState.VERIFIED_HAS_ALLERGY;
        } else if ("NONE_KNOWN".equals(status)) {
            state = ConclusionState.VERIFIED_NO_ALLERGY;
        } else {
            state = ConclusionState.UNKNOWN_PENDING;
        }
        return new Conclusion(state, headline(state), List.copyOf(confirmed), List.copyOf(pending));
    }

    /** 三态统一中文口径（所有过敏结论展示共用同一措辞）。 */
    public static String headline(ConclusionState state) {
        return switch (state == null ? ConclusionState.UNKNOWN_PENDING : state) {
            case VERIFIED_HAS_ALLERGY -> "已核实有过敏（有过敏史）";
            case VERIFIED_NO_ALLERGY -> "已核实无过敏（无已知过敏）";
            case UNKNOWN_PENDING -> "未知待核实（过敏史未知，不能视为无过敏）";
        };
    }

    public static boolean isConfirmed(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        return "CONFIRMED".equals(normalized) || "ACTIVE".equals(normalized);
    }

    public static boolean isPending(String status) {
        return status != null && "PENDING".equalsIgnoreCase(status.trim());
    }

    public static String label(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "PENDING" -> "待核";
            case "CONFIRMED", "ACTIVE" -> "已确认";
            case "EXCLUDED" -> "已排除";
            default -> status.trim();
        };
    }
}
