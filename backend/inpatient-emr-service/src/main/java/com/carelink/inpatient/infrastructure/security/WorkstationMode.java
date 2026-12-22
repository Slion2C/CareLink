package com.carelink.inpatient.infrastructure.security;

import java.util.Locale;

/**
 * 工作站会话维度。缺省 null 表示不启用工作站隔离，兼容既有标准联调 JWT 与单测。
 */
public enum WorkstationMode {
    INPATIENT,
    OUTPATIENT;

    /**
     * 解析可选工作站值：空/空白返回 null，合法值返回枚举，非法值抛出 IllegalArgumentException。
     */
    public static WorkstationMode parseOptional(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        try {
            return WorkstationMode.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("工作站类型无效: " + raw, ex);
        }
    }
}
