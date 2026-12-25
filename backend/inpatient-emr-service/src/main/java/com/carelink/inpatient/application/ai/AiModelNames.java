package com.carelink.inpatient.application.ai;

import java.util.Locale;
import java.util.Set;

/**
 * 模型标识统一来源：落库/接口传输保留原始标识（真实模型名或降级标记），
 * 展示层统一经 {@link #displayLabel(String)} 转中文，避免各处把 stub/rule
 * 直接展示、或把降级结果冒充真实模型。
 */
public final class AiModelNames {

    /** 本地模拟桩（StubAiPort）返回的标识。 */
    public static final String STUB = "stub";
    /** 无模型参与、纯规则降级时的标识。 */
    public static final String RULE = "rule";

    private static final Set<String> DEGRADED = Set.of(STUB, RULE, "local-stub", "unknown", "none");
    private static final int MAX_LENGTH = 64;

    private AiModelNames() {
    }

    /** 响应模型标识归一化：为空视为模拟桩，超长截断到落库列宽。 */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return STUB;
        }
        String trimmed = raw.trim();
        return trimmed.length() <= MAX_LENGTH ? trimmed : trimmed.substring(0, MAX_LENGTH);
    }

    /** 是否为降级标识（模拟桩/规则/未知），不代表真实模型参与。 */
    public static boolean isDegraded(String raw) {
        return raw == null || raw.isBlank()
                || DEGRADED.contains(raw.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 展示名：真实模型显示其原始标识；降级统一标「规则/模拟降级」；
     * 尚无标识（如生成任务排队中）标「模型待确定」，不冒充降级或真实模型。
     */
    public static String displayLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "模型待确定";
        }
        return isDegraded(raw) ? "规则/模拟降级" : normalize(raw);
    }
}
