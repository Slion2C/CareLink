package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 把余组错误响应体转成领域异常。能读到整数 code 时按业务码映射，并只保留 message 文本。
 * 空体或非 JSON 回退到 HTTP 状态码。
 */
public final class JointErrorBodies {

    private JointErrorBodies() {
    }

    public static RuntimeException toException(int httpStatus, String body, ObjectMapper objectMapper) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty() || objectMapper == null || !text.startsWith("{")) {
            return JointErrorMapper.fromHttpStatus(httpStatus, text);
        }
        try {
            JsonNode node = objectMapper.readTree(text);
            JsonNode codeNode = node.get("code");
            if (node.isObject() && codeNode != null && codeNode.isIntegralNumber()) {
                String message = node.hasNonNull("message") ? node.get("message").asText() : null;
                return JointErrorMapper.fromBusinessCodeOrHttp(codeNode.intValue(), httpStatus, message);
            }
        } catch (Exception ignored) {
            return JointErrorMapper.fromHttpStatus(httpStatus, text);
        }
        return JointErrorMapper.fromHttpStatus(httpStatus, text);
    }
}
