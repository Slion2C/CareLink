package com.carelink.inpatient.application.allergy;

import java.util.Locale;

/**
 * 过敏明细状态语义：仅 CONFIRMED（及历史测试桩 ACTIVE）可作为已确认过敏事实；
 * PENDING 必须显式标注“待核”，避免在 EMR、SBAR 与 AI 上下文中混写为已确认。
 */
public final class AllergyStatusText {

    private AllergyStatusText() {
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
