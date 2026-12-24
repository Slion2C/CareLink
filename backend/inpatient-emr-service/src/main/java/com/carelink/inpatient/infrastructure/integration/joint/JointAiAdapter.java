package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.util.UUID;

/**
 * AI-002 走 Feign，AI-001 的 SSE 走 WebClient。事件类型取自 SSE 的 event 字段，不把 done/error 当成 delta。
 * requestId 与 traceId 分离：每次调用生成唯一 requestId（调用方常把 traceId 当 requestId 传入，
 * 同一请求内多次 AI 调用会撞号），traceId 仍经 X-Request-Id 头透传。
 * EMR_CHAT 的 structured 用法与 NURSE_TASK_ASSIGN 未在余组注册：joint 失败时不抛错，
 * 返回空 output 触发沈组本地/规则降级（助手本地答复、护士派工规则排序）。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointAiAdapter implements AiPort {

    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {
            };

    private final AiInternalFeignClient ai;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final String serviceId;
    private final String serviceSecret;

    @Autowired
    public JointAiAdapter(
            AiInternalFeignClient ai,
            ObjectMapper objectMapper,
            @Value("${carelink.ai-base-url}") String aiBaseUrl,
            @Value("${carelink.integration.internal-service-id:}") String serviceId,
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret
    ) {
        this(ai, objectMapper, WebClient.builder().baseUrl(aiBaseUrl).build(), serviceId, serviceSecret);
    }

    public JointAiAdapter(
            AiInternalFeignClient ai,
            ObjectMapper objectMapper,
            WebClient webClient,
            String serviceId,
            String serviceSecret
    ) {
        this.ai = ai;
        this.objectMapper = objectMapper;
        this.webClient = webClient;
        this.serviceId = serviceId;
        this.serviceSecret = serviceSecret;
    }

    @Override
    public Flux<AiStreamEvent> chatStream(AiChatRequest request) {
        String traceId = TraceContext.currentTraceId();
        AiChatRequest outbound = request == null ? null : new AiChatRequest(
                newRequestId(), request.sceneCode(), request.messages(), request.promptVersion());
        return webClient.post()
                .uri("/internal/v1/ai/chat/stream")
                .headers(headers -> JointOutboundHeaders.apply(headers::set, serviceId, serviceSecret, traceId))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(outbound)
                .retrieve()
                .onStatus(HttpStatusCode::isError, response -> response.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(body -> JointErrorBodies.toException(response.statusCode().value(), body, objectMapper)))
                .bodyToFlux(SSE_TYPE)
                .map(sse -> toEvent(outbound == null ? null : outbound.requestId(), sse));
    }

    @Override
    public AiStructuredResponse structured(AiStructuredRequest request) {
        String requestId = newRequestId();
        AiStructuredRequest outbound = request == null ? null : new AiStructuredRequest(
                requestId, request.sceneCode(), request.schemaVersion(), request.input());
        try {
            RemoteEnvelope<AiStructuredResponse> envelope = ai.structured(outbound);
            AiStructuredResponse response =
                    JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            return response.requestId() == null
                    ? new AiStructuredResponse(requestId, response.modelVersion(),
                            response.promptVersion(), response.output())
                    : response;
        } catch (RuntimeException ex) {
            if (request != null && (request.sceneCode() == InpatientAiScene.EMR_CHAT
                    || request.sceneCode() == InpatientAiScene.NURSE_TASK_ASSIGN)) {
                // 未注册场景降级：空 output 让调用方走本地/规则路径，不依赖余组注册新场景。
                return new AiStructuredResponse(requestId, "degraded-local", request.schemaVersion(),
                        objectMapper.createObjectNode());
            }
            throw ex;
        }
    }

    private static String newRequestId() {
        return "ai-" + UUID.randomUUID().toString().replace("-", "");
    }

    private AiStreamEvent toEvent(String fallbackRequestId, ServerSentEvent<String> sse) {
        String rawEvent = sse.event();
        String data = sse.data() == null ? "" : sse.data().trim();
        if ("[DONE]".equals(data)) {
            String event = blank(rawEvent) || "message".equals(rawEvent) ? "done" : rawEvent;
            return new AiStreamEvent(event, fallbackRequestId, null, "stop", null, null);
        }
        if (data.isEmpty()) {
            return new AiStreamEvent(blank(rawEvent) ? "message" : rawEvent, fallbackRequestId, null, null, null, null);
        }
        String requestId = fallbackRequestId;
        String delta = null;
        String finishReason = null;
        String errorCode = null;
        String traceId = null;
        if (data.startsWith("{")) {
            try {
                JsonNode node = objectMapper.readTree(data);
                requestId = text(node, "requestId", fallbackRequestId);
                delta = text(node, "delta", null);
                finishReason = text(node, "finishReason", null);
                errorCode = text(node, "errorCode", null);
                traceId = text(node, "traceId", null);
            } catch (Exception ex) {
                throw new DomainExceptions.ExternalServiceException("无法解析 AI 事件流", ex);
            }
        } else {
            delta = data;
        }
        String event = rawEvent;
        if (blank(event) || "message".equals(event)) {
            if (errorCode != null) {
                event = "error";
            } else if (finishReason != null) {
                event = "done";
            } else if (delta != null) {
                event = "delta";
            } else {
                event = "message";
            }
        }
        return new AiStreamEvent(event, requestId, delta, finishReason, errorCode, traceId);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String text(JsonNode node, String field, String fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        return value.asText();
    }
}
