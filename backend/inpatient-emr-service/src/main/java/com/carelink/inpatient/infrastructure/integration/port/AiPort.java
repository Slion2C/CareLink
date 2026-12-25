package com.carelink.inpatient.infrastructure.integration.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.databind.JsonNode;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 公共 AI 防腐层。AI-001 走 SSE，AI-002 读取结构化 output。
 * 场景字段仍在对接评审中，本端口只携带 sceneCode 与不透明 JSON，不在这里发明临床字段。
 * 模型不直接写病历；脱敏、证据和确认令牌由住院服务负责。
 */
public interface AiPort {

    Flux<AiStreamEvent> chatStream(AiChatRequest request);

    AiStructuredResponse structured(AiStructuredRequest request);

    /**
     * 原生 Function Calling：请求带 tools 定义，模型返回 tool_calls。
     * 默认实现表示当前适配器不支持，调用方降级规则路由。
     */
    default AiToolCallResponse toolCall(AiToolCallRequest request) {
        return null;
    }

    record AiToolDefinition(String name, String description, JsonNode parametersSchema) {
    }

    /** 链式调用的一条历史消息：tool 角色携带 toolCallId 与工具结果。 */
    record AiToolMessage(String role, String content, String toolCallId, String toolName,
                         JsonNode arguments) {
        public static AiToolMessage user(String content) {
            return new AiToolMessage("user", content, null, null, null);
        }

        public static AiToolMessage assistantToolCall(String toolCallId, String toolName, JsonNode arguments) {
            return new AiToolMessage("assistant", null, toolCallId, toolName, arguments);
        }

        public static AiToolMessage toolResult(String toolCallId, String toolName, String content) {
            return new AiToolMessage("tool", content, toolCallId, toolName, null);
        }
    }

    record AiToolCallRequest(String requestId, InpatientAiScene sceneCode, String userMessage,
                             List<AiToolDefinition> tools, List<AiToolMessage> history) {
        public AiToolCallRequest(String requestId, InpatientAiScene sceneCode, String userMessage,
                                 List<AiToolDefinition> tools) {
            this(requestId, sceneCode, userMessage, tools, List.of());
        }
    }

    /** toolName 为空表示模型决定不调用工具，此时 content 为最终回答。 */
    record AiToolCallResponse(String toolName, JsonNode arguments, String modelVersion,
                              String content, String toolCallId) {
        public AiToolCallResponse(String toolName, JsonNode arguments, String modelVersion) {
            this(toolName, arguments, modelVersion, null, null);
        }
    }

    /**
     * 住院 sceneCode。EMR_CHAT 仅 AI-001、NURSE_TASK_ASSIGN 未在余组注册：
     * joint structured 调用失败时适配器降级为空 output，调用方走本地/规则路径。
     * requestId 由 joint 适配器每调用生成唯一值，与 traceId 分离，调用方传值仅作本地关联。
     */
    enum InpatientAiScene {
        EMR_GENERATION,
        DOCTOR_INTENT,
        INPATIENT_DOCTOR_RANK,
        PATHWAY_RECOMMEND,
        ORDER_REVIEW,
        HANDOVER_SUMMARY,
        NURSE_TASK_ASSIGN,
        EMR_CHAT
    }

    record AiMessage(String role, String content) {
        public AiMessage {
            if (!"user".equals(role) && !"assistant".equals(role)) {
                throw new DomainExceptions.ValidationException("AI 消息 role 仅允许 user 或 assistant");
            }
        }
    }

    record AiChatRequest(
            String requestId,
            InpatientAiScene sceneCode,
            List<AiMessage> messages,
            String promptVersion
    ) {
    }

    record AiStructuredRequest(
            String requestId,
            InpatientAiScene sceneCode,
            String schemaVersion,
            JsonNode input
    ) {
        public AiStructuredRequest {
            if (schemaVersion == null || schemaVersion.isBlank()) {
                schemaVersion = "1";
            }
            if (!"1".equals(schemaVersion)) {
                throw new DomainExceptions.ValidationException("AI schemaVersion 仅支持 \"1\"");
            }
        }
    }

    record AiStructuredResponse(
            String requestId,
            String modelVersion,
            String promptVersion,
            JsonNode output
    ) {
    }

    /**
     * SSE 事件。delta 为增量，done 带 finishReason，error 带错误码与 traceId。
     */
    record AiStreamEvent(
            String event,
            String requestId,
            String delta,
            String finishReason,
            String errorCode,
            String traceId,
            String modelVersion
    ) {
        public AiStreamEvent(String event, String requestId, String delta,
                             String finishReason, String errorCode, String traceId) {
            this(event, requestId, delta, finishReason, errorCode, traceId, null);
        }
    }
}
