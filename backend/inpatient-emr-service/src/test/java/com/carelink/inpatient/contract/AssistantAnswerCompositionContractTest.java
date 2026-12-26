package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoSeedNumbers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 真实模型二次组织回答契约测试：
 * 患者工具执行后，必须把用户问题与脱敏工具数据交给模型，由模型按问题生成最终回复；
 * 不能把整段患者信息模板原样当作答案，且提示词须要求只回答当前问题、不编造。
 */
@SpringBootTest(properties = {
        "carelink.integration.mode=local-stub",
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.local-ai.enabled=true",
        "carelink.local-ai.api-key=test-compose-secret-never-leak",
        "carelink.local-ai.model=deepseek-chat",
        "carelink.local-ai.timeout-ms=5000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AssistantAnswerCompositionContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> REQUEST_BODIES = new CopyOnWriteArrayList<>();
    private static HttpServer mockServer;

    @DynamicPropertySource
    static void registerMockServer(DynamicPropertyRegistry registry) throws IOException {
        if (mockServer == null) {
            mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                REQUEST_BODIES.add(body);
                ObjectNode response = MAPPER.createObjectNode();
                response.put("id", "chatcmpl-compose-test");
                response.put("model", "deepseek-chat");
                ArrayNode choices = response.putArray("choices");
                ObjectNode choice = choices.addObject();
                choice.put("index", 0);
                ObjectNode message = choice.putObject("message");
                message.put("role", "assistant");
                JsonNode sent = MAPPER.readTree(body);
                if (sent.has("tools")) {
                    String userText = sent.path("messages").path(1).path("content").asText("");
                    if (userText.contains("床位")) {
                        message.put("content", "");
                        ArrayNode toolCalls = message.putArray("tool_calls");
                        ObjectNode call = toolCalls.addObject();
                        call.put("id", "call_patient_info");
                        call.put("type", "function");
                        ObjectNode function = call.putObject("function");
                        function.put("name", "patient_info");
                        function.put("arguments", "{}");
                        choice.put("finish_reason", "tool_calls");
                    } else {
                        message.put("content", "");
                        choice.put("finish_reason", "stop");
                    }
                } else {
                    String userText = sent.path("messages").path(1).path("content").asText("");
                    String reply = userText.contains("\"toolData\"")
                            ? "患者 10005 目前住在 W01 心内科一病区 502-01 床。"
                            : "默认回答";
                    message.put("content", MAPPER.writeValueAsString(java.util.Map.of("reply", reply)));
                    choice.put("finish_reason", "stop");
                }
                byte[] bytes = MAPPER.writeValueAsBytes(response);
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

    private String loginAttending() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ATTENDING\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("患者工具结果必须二次交给模型按问题组织最终回答，而不是原样输出患者信息模板")
    void patientToolResultIsComposedByModelForTheAskedQuestion() throws Exception {
        REQUEST_BODIES.clear();
        String attending = loginAttending();
        Long e2 = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no = '" + DemoSeedNumbers.inpatientNo(2) + "'", Long.class);
        assertThat(e2).isNotNull();

        String body = objectMapper.writeValueAsString(java.util.Map.of(
                "message", "患者10005住在哪个床位",
                "encounterId", Long.toString(e2)));
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.path("toolUsed").asText()).isEqualTo("patient_info");
        assertThat(data.path("reply").asText())
                .isEqualTo("患者 10005 目前住在 W01 心内科一病区 502-01 床。");
        assertThat(data.path("reply").asText()).doesNotContain("【患者信息】");

        boolean hasCompositionRequest = false;
        boolean promptFocusesQuestion = false;
        for (String requestBody : REQUEST_BODIES) {
            JsonNode request = objectMapper.readTree(requestBody);
            String userContent = request.path("messages").path(1).path("content").asText("");
            if (userContent.contains("\"toolData\"")) {
                hasCompositionRequest = true;
                assertThat(userContent).contains("\"question\"").contains("502-01");
                String systemPrompt = request.path("messages").path(0).path("content").asText("");
                assertThat(systemPrompt).contains("只回答");
            }
            if (request.path("messages").path(0).path("content").asText("").contains("只回答")) {
                promptFocusesQuestion = true;
            }
        }
        assertThat(hasCompositionRequest).isTrue();
        assertThat(promptFocusesQuestion).isTrue();
    }
}
