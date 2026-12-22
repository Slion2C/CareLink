package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.stub.LocalAiProperties;
import com.carelink.inpatient.infrastructure.integration.stub.LocalOpenAiCompatibleAiPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalOpenAiCompatibleAiPortUnitTest {

    private static final String SECRET = "unit-local-secret-never-print";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicInteger responseStatus = new AtomicInteger(200);
    private final AtomicReference<String> responseBody = new AtomicReference<>("");
    private final AtomicReference<String> responseContentType = new AtomicReference<>("application/json; charset=utf-8");
    private final AtomicReference<String> lastAuth = new AtomicReference<>("");
    private final AtomicReference<String> lastRequestBody = new AtomicReference<>("");
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", responseContentType.get());
            exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private LocalOpenAiCompatibleAiPort adapter(String apiKey, String baseUrl) {
        LocalAiProperties properties = new LocalAiProperties();
        properties.setEnabled(true);
        properties.setApiKey(apiKey);
        properties.setBaseUrl(baseUrl);
        properties.setModel("unit-model");
        properties.setTimeoutMs(3000L);
        properties.setTemperature(0.2d);
        return new LocalOpenAiCompatibleAiPort(properties, objectMapper);
    }

    private String mockBaseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
    }

    @Test
    void propertiesToStringMasksApiKeyAndMarksEmptyKey() {
        LocalAiProperties properties = new LocalAiProperties();
        properties.setApiKey(SECRET);
        assertThat(properties.toString()).doesNotContain(SECRET).contains("apiKey='***'");
        properties.setApiKey("");
        assertThat(properties.toString()).contains("apiKey='<empty>'");
    }

    @Test
    void rejectsMissingRequestAndEmptyApiKeyWithoutLeakingSecrets() {
        LocalOpenAiCompatibleAiPort port = adapter("", mockBaseUrl());
        ObjectNode input = objectMapper.createObjectNode();
        input.put("probe", true);

        assertThatThrownBy(() -> port.structured(new AiPort.AiStructuredRequest(
                "req-empty-key", AiPort.InpatientAiScene.EMR_GENERATION, "1", input)))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class)
                .hasMessageContaining("未配置 API Key");
        assertThatThrownBy(() -> port.chatStream(new AiPort.AiChatRequest(
                "req-empty-key-stream", AiPort.InpatientAiScene.EMR_CHAT,
                List.of(new AiPort.AiMessage("user", "你好")), "v1")))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class)
                .hasMessageContaining("未配置 API Key");
        assertThatThrownBy(() -> port.structured(new AiPort.AiStructuredRequest(
                " ", AiPort.InpatientAiScene.EMR_GENERATION, "1", input)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.structured(new AiPort.AiStructuredRequest(
                "req-no-scene", null, "1", input)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void parsesMarkdownFencedJsonForOrderReviewAndSendsOpenAiCompatibleRequestBody() throws Exception {
        responseBody.set("""
                {
                  "model": "mock-review-model",
                  "choices": [
                    {
                      "message": {
                        "content": "```json\\n{\\"explanation\\":\\"需复核肾功能与剂量\\",\\"warnings\\":[\\"注意肾功能\\"]}\\n```"
                      }
                    }
                  ]
                }
                """);
        LocalOpenAiCompatibleAiPort port = adapter(SECRET, mockBaseUrl());
        ObjectNode input = objectMapper.createObjectNode();
        input.put("orderId", "7001");

        AiPort.AiStructuredResponse response = port.structured(new AiPort.AiStructuredRequest(
                "req-review-1", AiPort.InpatientAiScene.ORDER_REVIEW, "1", input));

        assertThat(response.requestId()).isEqualTo("req-review-1");
        assertThat(response.modelVersion()).isEqualTo("mock-review-model");
        assertThat(response.promptVersion()).isEqualTo("local-openai-v1");
        assertThat(response.output().path("explanation").asText()).isEqualTo("需复核肾功能与剂量");
        assertThat(response.output().path("warnings").toString()).contains("注意肾功能");

        assertThat(lastAuth.get()).isEqualTo("Bearer " + SECRET);
        JsonNode sent = objectMapper.readTree(lastRequestBody.get());
        assertThat(sent.path("model").asText()).isEqualTo("unit-model");
        assertThat(sent.path("response_format").path("type").asText()).isEqualTo("json_object");
        assertThat(sent.path("messages").size()).isEqualTo(2);
        assertThat(sent.path("messages").path(0).path("content").asText())
                .contains("严禁编造").contains("ORDER_REVIEW")
                .contains("explanation");
        assertThat(lastRequestBody.get()).doesNotContain(SECRET);
    }

    @Test
    void parsesHandoverSummaryJsonAndFallsBackToConfiguredModelWhenResponseModelBlank() throws Exception {
        responseBody.set("""
                {
                  "model": "",
                  "choices": [
                    {
                      "message": {
                        "content": "{\\"items\\":[{\\"encounterId\\":\\"IP-1\\",\\"recommendation\\":\\"复查血常规\\"}]}"
                      }
                    }
                  ]
                }
                """);
        LocalOpenAiCompatibleAiPort port = adapter(SECRET, mockBaseUrl());
        ObjectNode input = objectMapper.createObjectNode();
        input.put("encounterId", "IP-1");

        AiPort.AiStructuredResponse response = port.structured(new AiPort.AiStructuredRequest(
                "req-handover-1", AiPort.InpatientAiScene.HANDOVER_SUMMARY, "1", input));

        assertThat(response.modelVersion()).isEqualTo("unit-model");
        assertThat(response.output().path("items").size()).isEqualTo(1);
        assertThat(response.output().path("items").path(0).path("encounterId").asText()).isEqualTo("IP-1");
        assertThat(response.output().path("items").path(0).path("recommendation").asText()).isEqualTo("复查血常规");
        JsonNode sent = objectMapper.readTree(lastRequestBody.get());
        assertThat(sent.path("messages").path(0).path("content").asText())
                .contains("HANDOVER_SUMMARY").contains("items");
    }

    @Test
    void mapsRemoteErrorToExternalServiceExceptionWithoutLeakingKey() {
        responseStatus.set(401);
        responseBody.set("{\"error\":{\"message\":\"Invalid API key " + SECRET + "\"}}");
        LocalOpenAiCompatibleAiPort port = adapter(SECRET, mockBaseUrl());
        ObjectNode input = objectMapper.createObjectNode();
        input.put("probe", true);

        assertThatThrownBy(() -> port.structured(new AiPort.AiStructuredRequest(
                "req-error", AiPort.InpatientAiScene.EMR_GENERATION, "1", input)))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(SECRET));
    }

    @Test
    void chatStreamParsesOpenAiSseDeltasAndDoneEvent() throws Exception {
        responseContentType.set("text/event-stream; charset=utf-8");
        responseBody.set("""
                data: {"choices":[{"delta":{"content":"既往"}}]}

                data: {"choices":[{"delta":{"content":"高血压"}}]}

                data: [DONE]

                """);
        LocalOpenAiCompatibleAiPort port = adapter(SECRET, mockBaseUrl());

        List<AiPort.AiStreamEvent> events = port.chatStream(new AiPort.AiChatRequest(
                        "req-stream-1",
                        AiPort.InpatientAiScene.EMR_CHAT,
                        List.of(new AiPort.AiMessage("user", "请总结既往史")),
                        "v1"))
                .collectList()
                .block(Duration.ofSeconds(5));

        assertThat(events).isNotNull().hasSize(3);
        String deltas = events.stream()
                .filter(event -> "delta".equals(event.event()))
                .map(AiPort.AiStreamEvent::delta)
                .reduce("", String::concat);
        assertThat(deltas).isEqualTo("既往高血压");
        AiPort.AiStreamEvent done = events.get(2);
        assertThat(done.event()).isEqualTo("done");
        assertThat(done.requestId()).isEqualTo("req-stream-1");
        assertThat(done.finishReason()).isEqualTo("stop");
        assertThat(done.delta()).isNull();

        assertThat(lastAuth.get()).isEqualTo("Bearer " + SECRET);
        JsonNode sent = objectMapper.readTree(lastRequestBody.get());
        assertThat(sent.path("stream").asBoolean()).isTrue();
        assertThat(sent.path("model").asText()).isEqualTo("unit-model");
        assertThat(sent.path("messages").size()).isEqualTo(1);
        assertThat(lastRequestBody.get()).doesNotContain(SECRET);
    }
}
