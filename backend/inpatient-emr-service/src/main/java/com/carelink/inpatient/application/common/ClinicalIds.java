package com.carelink.inpatient.application.common;

import com.carelink.inpatient.domain.exception.DomainExceptions;

/**
 * 临床业务 ID / 必填文本解析公共工具。
 */
public final class ClinicalIds {

    private ClinicalIds() {
    }

    public static String requiredText(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return raw.trim();
    }

    public static long parsePositiveId(String raw, String label) {
        String text = requiredText(raw, label);
        long value;
        try {
            value = Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
        if (value <= 0) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
        return value;
    }

    public static long parseId(String raw, String label) {
        String text = requiredText(raw, label);
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }
}
