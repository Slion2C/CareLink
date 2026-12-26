package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 把上游错误响应体转成领域异常。仅当响应体是 JSON 对象时才保留其 message 文本
 * （截断至 200 字）；空体、非 JSON（如网关 HTML 错误页）或解析失败一律不透传原文，
 * 只按 HTTP 状态码映射为通用文案，避免把上游内部细节暴露给调用方。
 */
public final class JointErrorBodies {

    private static final int MAX_MESSAGE_LENGTH = 200;

    private JointErrorBodies() {
    }

    public static RuntimeException toException(int httpStatus, String body, ObjectMapper objectMapper) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty() || objectMapper == null || !text.startsWith("{")) {
            return JointErrorMapper.fromHttpStatus(httpStatus, null);
        }
        try {
            JsonNode node = objectMapper.readTree(text);
            if (node.isObject()) {
                String message = node.hasNonNull("message") && node.get("message").isTextual()
                        ? truncate(node.get("message").asText())
                        : null;
                JsonNode codeNode = node.get("code");
                if (codeNode != null && codeNode.isIntegralNumber()) {
                    return JointErrorMapper.fromBusinessCodeOrHttp(codeNode.intValue(), httpStatus, message);
                }
                return JointErrorMapper.fromHttpStatus(httpStatus, message);
            }
        } catch (Exception ignored) {
            return JointErrorMapper.fromHttpStatus(httpStatus, null);
        }
        return JointErrorMapper.fromHttpStatus(httpStatus, null);
    }

    private static String truncate(String message) {
        if (message == null) {
            return null;
        }
        String trimmed = message.trim();
        return trimmed.length() <= MAX_MESSAGE_LENGTH ? trimmed : trimmed.substring(0, MAX_MESSAGE_LENGTH);
    }
}
