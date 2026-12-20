package com.carelink.inpatient.application.config;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * JSON 列以文本落库，读出时只解析一次，避免 MySQL 与 H2 把同一段 JSON 再转义成字符串。
 */
public final class ConfigJson {

    private ConfigJson() {
    }

    public static String write(ObjectMapper objectMapper, JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("JSON 内容无法保存");
        }
    }

    public static JsonNode read(ObjectMapper objectMapper, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node.isTextual()) {
                String text = node.asText().trim();
                if (text.startsWith("{") || text.startsWith("[")) {
                    return objectMapper.readTree(text);
                }
            }
            return node;
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("JSON 列无法解析");
        }
    }
}
