package com.carelink.inpatient.application.config;

/**
 * 超上限加床写在 bed.remark 上的内部审批标记。只由加床超上限分支写入，判断必须用前缀。
 */
public final class BedApprovalMarks {

    public static final String PREFIX = "[CARELINK_APPROVAL:SECONDARY_REVIEW]";
    private static final String USER_GUARD = "[CARELINK_APPROVAL:";

    private BedApprovalMarks() {
    }

    public static boolean marked(String remark) {
        return remark != null && remark.startsWith(PREFIX);
    }

    public static String store(String reason, boolean overflow) {
        String body = reason == null ? "" : reason;
        if (body.startsWith(USER_GUARD)) {
            body = " " + body;
        }
        if (!overflow) {
            return clip(body, 255);
        }
        int budget = Math.max(0, 255 - PREFIX.length());
        if (body.length() > budget) {
            body = body.substring(0, budget);
        }
        return PREFIX + body;
    }

    public static String visible(String remark) {
        if (remark == null) {
            return null;
        }
        if (!remark.startsWith(PREFIX)) {
            return remark;
        }
        String rest = remark.substring(PREFIX.length());
        return rest.isBlank() ? null : rest;
    }

    private static String clip(String value, int max) {
        if (value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
