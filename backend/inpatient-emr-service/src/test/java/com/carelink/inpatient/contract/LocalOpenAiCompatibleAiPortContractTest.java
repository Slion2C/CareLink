package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.stub.LocalOpenAiCompatibleAiPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 本地模拟模式接入 OpenAI 兼容真实 AI 适配器红灯契约测试（完全离线，不访问外网；严禁编码实现方删改断言）：
 * 1. local-stub + carelink.local-ai.enabled=true 时装配 LocalOpenAiCompatibleAiPort；
 * 2. 请求携带 Bearer Authorization、model 与 json_object，成功走 AI_FUNCTION_CALLING；
 * 3. 远端错误时异常消息严禁泄露 API Key，并让业务调用方平滑降级为 FALLBACK_EXTRACTION。
 */
@SpringBootTest(properties = {
        "carelink.integration.mode=local-stub",
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.local-ai.enabled=true",
        "carelink.local-ai.api-key=test-local-secret-never-leak",
        "carelink.local-ai.model=deepseek-chat",
        "carelink.local-ai.timeout-ms=5000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class LocalOpenAiCompatibleAiPortContractTest {

    private static final String TEST_SECRET = "test-local-secret-never-leak";
    private static final AtomicInteger RESPONSE_STATUS = new AtomicInteger(200);
    private static final AtomicReference<String> RESPONSE_BODY = new AtomicReference<>("");
    private static final AtomicReference<String> LAST_AUTH_HEADER = new AtomicReference<>("");
    private static final AtomicReference<String> LAST_REQUEST_BODY = new AtomicReference<>("");
    private static HttpServer mockServer;

    @DynamicPropertySource
    static void registerMockOpenAiServer(DynamicPropertyRegistry registry) throws IOException {
        if (mockServer == null) {
            mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                LAST_AUTH_HEADER.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] reqBytes = exchange.getRequestBody().readAllBytes();
                LAST_REQUEST_BODY.set(new String(reqBytes, StandardCharsets.UTF_8));
                byte[] resBytes = RESPONSE_BODY.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(RESPONSE_STATUS.get(), resBytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(resBytes);
                }
            });
            mockServer.start();
        }
        int port = mockServer.getAddress().getPort();
        registry.add("carelink.local-ai.base-url", () -> "http://127.0.0.1:" + port + "/v1");
    }

    @AfterAll
    static void stopServer() {
        if (mockServer != null) {
            mockServer.stop(0);
            mockServer = null;
        }
    }

    @Autowired private AiPort aiPort;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    private String loginOutpatientAttending() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ATTENDING\",\"workstation\":\"OUTPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("local-stub + local-ai.enabled=true 装配真实 OpenAI 兼容适配器，打通 AI_FUNCTION_CALLING 且错误不泄密并优雅降级")
    void localAiAdapterAssemblesCallsOpenAiCompatibleEndpointAndPreservesRedLines() throws Exception {
        assertThat(aiPort).isInstanceOf(LocalOpenAiCompatibleAiPort.class);
        String attendingOp = loginOutpatientAttending();

        // 1. 正常 OpenAI 兼容返回 -> get_emr_history 走 AI_FUNCTION_CALLING 并带模型名
        RESPONSE_STATUS.set(200);
        RESPONSE_BODY.set("""
                {
                  "id": "chatcmpl-local-test-1",
                  "model": "deepseek-chat",
                  "choices": [
                    {
                      "index": 0,
                      "message": {
                        "role": "assistant",
                        "content": "{\\"draftText\\":\\"既往高血压3级5年（口服氨氯地平）、2型糖尿病2年（口服二甲双胍）；2021年腹腔镜阑尾切除术；无已知药物及食物过敏史。\\",\\"warnings\\":[]}"
                      },
                      "finish_reason": "stop"
                    }
                  ]
                }
                """);

        MvcResult okRes = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-local-ai-ok-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.result.synthesisMode", is("AI_FUNCTION_CALLING")))
                .andExpect(jsonPath("$.data.result.modelVersion", is("deepseek-chat")))
                .andExpect(jsonPath("$.data.result.degradedReason", nullValue()))
                .andReturn();

        String draft = objectMapper.readTree(okRes.getResponse().getContentAsString())
                .path("data").path("result").path("suggestedPastHistory").asText();
        assertThat(draft).contains("高血压").contains("糖尿病").contains("阑尾");
        assertThat(LAST_AUTH_HEADER.get()).isEqualTo("Bearer " + TEST_SECRET);

        JsonNode sentBody = objectMapper.readTree(LAST_REQUEST_BODY.get());
        assertThat(sentBody.path("model").asText()).isEqualTo("deepseek-chat");
        assertThat(sentBody.path("response_format").path("type").asText()).isEqualTo("json_object");
        assertThat(sentBody.path("messages").size()).isGreaterThanOrEqualTo(2);

        // 2. 远端 401/500 报错 -> 异常消息绝不泄露密钥，且业务层平滑降级 FALLBACK_EXTRACTION
        RESPONSE_STATUS.set(401);
        RESPONSE_BODY.set("{\"error\":{\"message\":\"Invalid API key " + TEST_SECRET + "\"}}");

        ObjectNode probeInput = objectMapper.createObjectNode();
        probeInput.put("probe", true);
        assertThatThrownBy(() -> aiPort.structured(new AiPort.AiStructuredRequest(
                "req-error-probe", AiPort.InpatientAiScene.EMR_GENERATION, "1", probeInput)))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(TEST_SECRET));

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-local-ai-fallback-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.synthesisMode", is("FALLBACK_EXTRACTION")))
                .andExpect(jsonPath("$.data.result.suggestedPastHistory").isNotEmpty());
    }
}
