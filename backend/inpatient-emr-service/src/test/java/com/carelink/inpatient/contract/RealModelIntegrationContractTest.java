package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoSeedNumbers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 真实模型接入闭环契约测试（OpenAI 兼容适配器 + 本地演示数据，Mock HTTP 代替公网）：
 * 1. AI 助手对话必须能消费真实模型 structured 返回的 reply，并在提示词中声明 {"reply":"..."} 结构；
 * 2. 医嘱预审必须记录真实模型 modelName 而非固定 "stub"；
 * 3. 医生意图解析必须记录真实模型 modelName 而非固定 "stub"。
 */
@SpringBootTest(properties = {
        "carelink.integration.mode=local-stub",
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.local-ai.enabled=true",
        "carelink.local-ai.api-key=test-model-secret-never-leak",
        "carelink.local-ai.model=deepseek-chat",
        "carelink.local-ai.timeout-ms=5000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class RealModelIntegrationContractTest {

    private static final List<String> REQUEST_BODIES = new CopyOnWriteArrayList<>();
    private static HttpServer mockServer;

    @DynamicPropertySource
    static void registerMockServer(DynamicPropertyRegistry registry) throws IOException {
        if (mockServer == null) {
            mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                REQUEST_BODIES.add(body);
                String content;
                if (body.contains("\"tools\"")) {
                    content = "";
                } else if (body.contains("ORDER_REVIEW")) {
                    content = "{\"explanation\":\"建议核对青霉素过敏史与配伍禁忌\",\"warnings\":[]}";
                } else if (body.contains("DOCTOR_INTENT")) {
                    content = "{\"actions\":[],\"warnings\":[]}";
                } else {
                    content = "{\"reply\":\"这是来自真实模型的回答\"}";
                }
                String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
                String response = "{\"id\":\"chatcmpl-real-model\",\"model\":\"deepseek-chat\","
                        + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\""
                        + escaped + "\"},\"finish_reason\":\"stop\"}]}";
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            mockServer.start();
        }
        registry.add("carelink.local-ai.base-url",
                () -> "http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void stopServer() {
        if (mockServer != null) {
            mockServer.stop(0);
            mockServer = null;
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clearRequests() {
        REQUEST_BODIES.clear();
    }

    private String login(String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private String encounterId(String inpatientNo) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", Long.class, inpatientNo);
        assertThat(id).isNotNull();
        return Long.toString(id);
    }

    @Test
    @DisplayName("真实模型结构化回复驱动 AI 助手 reply、医嘱预审与医生意图 modelName")
    void realModelStructuredOutputsDriveAssistantReviewAndIntentMetadata() throws Exception {
        String attending = login("ATTENDING");
        String e1 = encounterId(DemoSeedNumbers.inpatientNo(1));
        String e2 = encounterId(DemoSeedNumbers.inpatientNo(2));

        // 1. AI 助手：structured 返回 {"reply":"..."} 必须被消费为真实回复，提示词需声明 reply 字段
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"请说明住院病历质控重点\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.reply").value("这是来自真实模型的回答"))
                .andExpect(jsonPath("$.data.toolUsed").value("model_chat"));
        String chatSystemPrompt = null;
        for (String requestBody : REQUEST_BODIES) {
            JsonNode body = objectMapper.readTree(requestBody);
            if (body.has("tools")) {
                continue;
            }
            JsonNode messages = body.path("messages");
            if (messages.isArray() && messages.size() >= 1) {
                String system = messages.get(0).path("content").asText("");
                if (system.contains("EMR_CHAT") || system.contains("\"reply\"")) {
                    chatSystemPrompt = system;
                }
            }
        }
        assertThat(chatSystemPrompt).isNotNull();
        assertThat(chatSystemPrompt).contains("\"reply\"");

        // 2. 医嘱预审：真实模型 explanation 被拼接，且响应 modelName 为模型返回的真实名称
        JsonNode orders = objectMapper.readTree(mockMvc.perform(get(
                        "/api/inpatient/v1/encounters/" + e2 + "/orders?page=1&size=50")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("items");
        String allergyOrderId = null;
        for (JsonNode order : orders) {
            for (JsonNode item : order.path("items")) {
                if (item.path("itemName").asText().contains("阿莫西林")) {
                    allergyOrderId = order.path("orderId").asText();
                }
            }
        }
        assertThat(allergyOrderId).isNotBlank();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + e2 + "/ai/order-pre-reviews")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-real-model-review-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + allergyOrderId + "\",\"focus\":\"用药风险\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.modelName").value("deepseek-chat"))
                .andExpect(jsonPath("$.data.explanation").value(
                        org.hamcrest.Matchers.containsString("建议核对青霉素过敏史与配伍禁忌")));

        // 3. 医生意图解析：持久化的 model_name 使用真实模型版本，而不是硬编码 stub
        MvcResult intentRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + e1 + "/ai/intents")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-real-model-intent-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"utterance\":\"查看今天病区情况\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn();
        long intentId = Long.parseLong(objectMapper.readTree(intentRes.getResponse().getContentAsString())
                .path("data").path("intentId").asText());
        String modelName = jdbcTemplate.queryForObject(
                "SELECT model_name FROM doctor_intent WHERE id = ?", String.class, intentId);
        assertThat(modelName).isEqualTo("deepseek-chat");
    }
}
