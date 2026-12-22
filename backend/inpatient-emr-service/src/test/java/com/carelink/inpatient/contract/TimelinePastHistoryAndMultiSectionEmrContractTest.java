package com.carelink.inpatient.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 时间轴「越近越详」既往史提取 + 多章节 AI 病历生成红灯契约测试（完全离线，严禁编码实现方删改断言）：
 * 1. get_emr_history 对患者 10001 返回 >=4 条带 visitOrder / recencyRank / detailTier 的时间轴历史病历，
 *    recencyRank=1 为 DETAILED、2~3 为 SUMMARY、>=4 为 BRIEF，且送给 AI 的 sources 按 visitOrder 升序（由早到近）；
 * 2. 多章节 AI 门诊病历生成支持填充 treatmentPlan 等章节，同时硬锁定 physicalExam 医生原值、
 *    且在 allergyStatus=UNKNOWN 时拒绝 AI 在 pastHistory 编造“无过敏/体健”。
 */
@SpringBootTest(properties = {
        "carelink.integration.mode=local-stub",
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.local-ai.enabled=true",
        "carelink.local-ai.api-key=test-timeline-secret",
        "carelink.local-ai.model=deepseek-chat",
        "carelink.local-ai.timeout-ms=5000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class TimelinePastHistoryAndMultiSectionEmrContractTest {

    private static final AtomicReference<String> NEXT_RESPONSE = new AtomicReference<>("");
    private static final AtomicReference<String> LAST_REQUEST_BODY = new AtomicReference<>("");
    private static HttpServer mockServer;

    @DynamicPropertySource
    static void registerServer(DynamicPropertyRegistry registry) throws IOException {
        if (mockServer == null) {
            mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/v1/chat/completions", exchange -> {
                LAST_REQUEST_BODY.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] res = NEXT_RESPONSE.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, res.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(res);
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
    @DisplayName("get_emr_history 为患者 10001 按时间轴打标 visitOrder/recencyRank/detailTier 且由早到近送入 AI")
    void pastHistoryEmrToolAppliesRecencyTimelineTiersAndOrdersAscendingForAi() throws Exception {
        String attendingOp = loginOutpatientAttending();
        NEXT_RESPONSE.set("""
                {
                  "id": "chatcmpl-timeline-1",
                  "model": "deepseek-chat",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "content": "{\\"draftText\\":\\"2021年行腹腔镜阑尾切除术；2024年起诊断原发性高血压3级并规律口服氨氯地平；2026年8月合并2型糖尿病（二甲双胍控糖）；2026年11月因胸闷伴血压波动复诊调整降压方案。无已知药物及食物过敏史。\\",\\"warnings\\":[]}"
                    },
                    "finish_reason": "stop"
                  }]
                }
                """);

        MvcResult res = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-timeline-10001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.synthesisMode", is("AI_FUNCTION_CALLING")))
                .andExpect(jsonPath("$.data.result.sources.length()", greaterThanOrEqualTo(4)))
                .andReturn();

        JsonNode sources = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("result").path("sources");
        assertThat(sources.get(0).path("recencyRank").asInt()).isEqualTo(1);
        assertThat(sources.get(0).path("detailTier").asText()).isEqualTo("DETAILED");
        assertThat(sources.get(1).path("recencyRank").asInt()).isEqualTo(2);
        assertThat(sources.get(1).path("detailTier").asText()).isEqualTo("SUMMARY");
        assertThat(sources.get(2).path("recencyRank").asInt()).isEqualTo(3);
        assertThat(sources.get(2).path("detailTier").asText()).isEqualTo("SUMMARY");
        assertThat(sources.get(3).path("recencyRank").asInt()).isEqualTo(4);
        assertThat(sources.get(3).path("detailTier").asText()).isEqualTo("BRIEF");

        // 校验发给 AI 的上下文按时间轴由早到近（visitOrder 升序）排布且系统提示词包含详略梯度指令
        JsonNode sent = objectMapper.readTree(LAST_REQUEST_BODY.get());
        String systemPrompt = sent.path("messages").get(0).path("content").asText();
        String userContent = sent.path("messages").get(1).path("content").asText();
        assertThat(systemPrompt).contains("时间轴").contains("DETAILED").contains("BRIEF");
        int jsonStart = userContent.indexOf('{');
        JsonNode sentInput = objectMapper.readTree(userContent.substring(jsonStart));
        JsonNode aiSources = sentInput.path("sources");
        List<Integer> visitOrders = new ArrayList<>();
        for (JsonNode row : aiSources) {
            visitOrders.add(row.path("visitOrder").asInt());
        }
        assertThat(visitOrders).isSorted();
        assertThat(visitOrders.get(0)).isEqualTo(1);
        assertThat(aiSources.get(aiSources.size() - 1).path("recencyRank").asInt()).isEqualTo(1);
        assertThat(aiSources.get(aiSources.size() - 1).path("detailTier").asText()).isEqualTo("DETAILED");
    }

    @Test
    @DisplayName("多章节 AI 门诊病历填充 treatmentPlan，硬锁定 physicalExam 原值并在 UNKNOWN 过敏下拒绝编造无过敏")
    void multiSectionAiEmrGenerationPopulatesTreatmentPlanLocksPhysicalExamAndGuardsUnknownAllergy() throws Exception {
        String attendingOp = loginOutpatientAttending();

        // 1. 为患者 10002（过敏 UNKNOWN）保存门诊问诊草稿
        MvcResult consultRes = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/60002/consultation")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-ms-consult-60002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chiefComplaint": "咳嗽3天",
                                  "presentIllness": "3天前受凉后干咳，无咳痰",
                                  "pastHistory": "无特殊慢病史",
                                  "physicalExam": "体温 37.6 ℃；脉搏 86 次/分",
                                  "initialDiagnosis": "急性上呼吸道感染"
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = objectMapper.readTree(consultRes.getResponse().getContentAsString())
                .path("data").path("consultationId").asText();

        // 2. 配置模拟大模型返回多章节 JSON（故意夹带篡改体查与编造无过敏）
        NEXT_RESPONSE.set("""
                {
                  "id": "chatcmpl-emr-ms-1",
                  "model": "deepseek-chat",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "content": "{\\"draftText\\":\\"患者3天前受凉后出现阵发性干咳，无明显咳痰及发热寒战。\\",\\"sections\\":{\\"chiefComplaint\\":\\"阵发性干咳3天\\",\\"presentIllness\\":\\"患者3天前受凉后出现阵发性干咳，无明显咳痰及发热寒战。\\",\\"pastHistory\\":\\"无已知药物过敏史，平素体健。\\",\\"physicalExam\\":\\"体温 36.5 ℃，双肺听诊正常（AI企图篡改体查）\\",\\"diagnosis\\":\\"急性上呼吸道感染\\",\\"treatmentPlan\\":\\"建议完善血常规及CRP检查，嘱多饮水休息，3日后症状无缓解及时复诊。\\"},\\"warnings\\":[]}"
                    },
                    "finish_reason": "stop"
                  }]
                }
                """);

        // 3. 发起 AI 门诊病历生成并轮询至 SUCCEEDED
        MvcResult genRes = mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-ms-gen-60002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "templateCode": "TPL_OUTPATIENT_INITIAL",
                                  "recordDate": "%s"
                                }
                                """.formatted(LocalDate.now())))
                .andExpect(status().isAccepted())
                .andReturn();
        String generationId = objectMapper.readTree(genRes.getResponse().getContentAsString())
                .path("data").path("generationId").asText();

        String recordId = null;
        for (int i = 0; i < 40; i++) {
            MvcResult poll = mockMvc.perform(get("/api/inpatient/v1/ai/emr-generations/" + generationId)
                            .header("Authorization", attendingOp))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode task = objectMapper.readTree(poll.getResponse().getContentAsString()).path("data");
            String status = task.path("status").asText();
            if ("SUCCEEDED".equals(status)) {
                recordId = task.path("recordId").asText();
                break;
            }
            if ("FAILED".equals(status)) {
                throw new AssertionError("AI 生成失败: " + task.path("errorMessage").asText());
            }
            Thread.sleep(50);
        }
        assertThat(recordId).isNotBlank();

        // 4. 按需查完整病历版本 F-05，校验各章节与安全红线
        MvcResult verRes = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/versions")
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode sections = objectMapper.readTree(verRes.getResponse().getContentAsString())
                .path("data").get(0).path("sections");

        String chief = sectionContent(sections, "chiefComplaint");
        String present = sectionContent(sections, "presentIllness");
        String past = sectionContent(sections, "pastHistory");
        String exam = sectionContent(sections, "physicalExam");
        String plan = sectionContent(sections, "treatmentPlan");

        assertThat(chief).contains("干咳3天");
        assertThat(present).contains("阵发性干咳");
        assertThat(plan).contains("血常规").contains("复诊");
        assertThat(plan).doesNotContain("咳嗽3天");
        // 体格检查必须硬锁定医生原始录入，绝不被 AI 篡改
        assertThat(exam).isEqualTo("体温 37.6 ℃；脉搏 86 次/分");
        assertThat(exam).doesNotContain("企图篡改").doesNotContain("36.5");
        // 过敏史 UNKNOWN 下绝不采纳 AI 编造的“无已知药物过敏史 / 平素体健”
        assertThat(past).isEqualTo("无特殊慢病史");
        assertThat(past).doesNotContain("无已知").doesNotContain("平素体健");
    }

    private static String sectionContent(JsonNode sections, String code) {
        for (JsonNode s : sections) {
            if (code.equals(s.path("code").asText())) {
                return s.path("content").asText("");
            }
        }
        return "";
    }
}
