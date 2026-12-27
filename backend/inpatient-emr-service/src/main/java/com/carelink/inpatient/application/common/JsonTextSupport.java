package com.carelink.inpatient.application.common;

import com.carelink.inpatient.infrastructure.json.SharedObjectMapper;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

/**
 * 统一 JSON 文本反解支持，避免在热点路径反复创建 ObjectMapper。
 */
public final class JsonTextSupport {

    private static final ObjectMapper SHARED_MAPPER = SharedObjectMapper.INSTANCE;

    private JsonTextSupport() {
    }

    /** 全仓共享的 ObjectMapper 单例（线程安全），禁止各处再 new。 */
    public static ObjectMapper sharedMapper() {
        return SHARED_MAPPER;
    }

    public static String unwrapJsonText(Object value) {
        if (value == null) return "{}";
        String text = value instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8)
                : String.valueOf(value);
        // H2 JSON 列可能返回带引号包裹的转义字符串
        if (text.length() > 1 && text.startsWith("\"") && text.endsWith("\"")) {
            try {
                return SHARED_MAPPER.readValue(text, String.class);
            } catch (Exception ignored) {
            }
        }
        return text;
    }
}
