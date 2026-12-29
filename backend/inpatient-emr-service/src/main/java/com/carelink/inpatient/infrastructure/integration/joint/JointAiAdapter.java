package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.OutboundCallBudget;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.AiPort;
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
import io.netty.channel.ChannelOption;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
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
    private final String yuServiceToken;
    private final JointAiPayloadAdapter payloadAdapter;

    @Autowired
    public JointAiAdapter(
            AiInternalFeignClient ai,
            ObjectMapper objectMapper,
            @Value("${carelink.ai-base-url}") String aiBaseUrl,
            @Value("${carelink.integration.internal-service-id:}") String serviceId,
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret,
            @Value("${carelink.integration.yu-service-token:}") String yuServiceToken,
            @Value("${carelink.integration.ai.connect-timeout-ms:2000}") long connectTimeoutMs,
            @Value("${carelink.integration.ai.response-timeout-ms:60000}") long responseTimeoutMs
    ) {
        this(ai, objectMapper, webClient(aiBaseUrl, connectTimeoutMs, responseTimeoutMs), serviceId, serviceSecret, yuServiceToken);
    }

    public JointAiAdapter(
            AiInternalFeignClient ai,
            ObjectMapper objectMapper,
            WebClient webClient,
            String serviceId,
            String serviceSecret
    ) {
        this(ai, objectMapper, webClient, serviceId, serviceSecret, null);
    }

    public JointAiAdapter(
            AiInternalFeignClient ai,
            ObjectMapper objectMapper,
            WebClient webClient,
            String serviceId,
            String serviceSecret,
            String yuServiceToken
    ) {
        this.ai = ai;
        this.objectMapper = objectMapper;
        this.webClient = webClient;
        this.serviceId = serviceId;
        this.serviceSecret = serviceSecret;
        this.yuServiceToken = yuServiceToken;
        this.payloadAdapter = new JointAiPayloadAdapter(objectMapper);
    }

    @Override
    public Flux<AiStreamEvent> chatStream(AiChatRequest request) {
        // 流式调用在响应式线程执行，ThreadLocal 预算只做发起门禁；单次上限仍由 WebClient 60s 收敛。
        OutboundCallBudget.checkOrThrow("AI 流式调用");
        String traceId = TraceContext.currentTraceId();
        AiChatRequest outbound = request == null ? null
                : payloadAdapter.prepareChat(request, newRequestId());
        return webClient.post()
                .uri("/internal/v1/ai/chat/stream")
                .headers(headers -> JointOutboundHeaders.apply(headers::set, serviceId, serviceSecret, yuServiceToken, traceId))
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
        JointAiPayloadAdapter.PreparedStructured prepared = request == null ? null
                : payloadAdapter.prepareStructured(request.sceneCode(), request.input());
        AiStructuredRequest outbound = request == null ? null : new AiStructuredRequest(
                requestId, request.sceneCode(), request.schemaVersion(),
                prepared == null ? null : prepared.input());
        try {
            RemoteEnvelope<AiStructuredResponse> envelope = ai.structured(outbound);
            AiStructuredResponse response =
                    JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
            JsonNode output = prepared == null
                    ? response.output()
                    : payloadAdapter.adaptStructuredOutput(request.sceneCode(), response.output(),
                            prepared.aliases());
            return new AiStructuredResponse(
                    response.requestId() == null ? requestId : response.requestId(),
                    response.modelVersion(),
                    response.promptVersion(),
                    output
            );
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

    /**
     * AI WebClient 显式连接/响应超时：单次模型调用预算上限 60s（配置超过上限时收敛），
     * 与前端 AI 同步 75s、助手总预算约 150s 对齐，避免后端单次调用吃掉全部预算。
     */
    private static WebClient webClient(String baseUrl, long connectTimeoutMs, long responseTimeoutMs) {
        long cappedResponseTimeoutMs = Math.min(
                Math.max(1000, responseTimeoutMs), JointAiFeignConfig.MAX_AI_CALL_TIMEOUT_MS);
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) Math.max(100, connectTimeoutMs))
                .responseTimeout(Duration.ofMillis(cappedResponseTimeoutMs));
        return WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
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
