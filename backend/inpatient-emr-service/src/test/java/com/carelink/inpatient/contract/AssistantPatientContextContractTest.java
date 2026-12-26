package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoSeedNumbers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 全局 AI 助手患者上下文能力契约测试（严禁编码实现方删改断言）：
 * 选中当前有权限的住院患者后，AI 助手必须支持读取：
 * 1. 患者信息（基本信息/住院与过敏状态）
 * 2. 病历摘要（仅脱敏摘要，不含敏感隐私）
 * 3. 当前有效医嘱（含项目与执行计划统计）
 * 4. 检验检查结果（标注来源与未核实状态）
 * 未选择患者时给出明确提示；无权或不存在患者时不泄露数据并返回可读错误。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AssistantPatientContextContractTest {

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

    private String encounterId(String inpatientNo) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", Long.class, inpatientNo);
        assertThat(id).isNotNull();
        return Long.toString(id);
    }

    private String chat(String token, String message, String encounterId) throws Exception {
        return chat(token, message, encounterId, null);
    }

    private String chat(String token, String message, String encounterId, String sessionId) throws Exception {
        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("message", message);
        if (encounterId != null) {
            payload.put("encounterId", encounterId);
        }
        if (sessionId != null) {
            payload.put("sessionId", sessionId);
        }
        return mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    @DisplayName("选中患者后 AI 助手可读取患者信息、病历摘要、有效医嘱与检验检查结果")
    void assistantReadsSelectedPatientInfoEmrOrdersAndDiagnostics() throws Exception {
        String attending = loginAttending();
        String e1 = encounterId(DemoSeedNumbers.inpatientNo(1));
        String e2 = encounterId(DemoSeedNumbers.inpatientNo(2));

        // 1. 患者信息：10001 无已知过敏
        String infoRes = chat(attending, "查看患者信息", e1);
        assertThat(objectMapper.readTree(infoRes).path("data").path("toolUsed").asText()).isEqualTo("patient_info");
        String infoReply = objectMapper.readTree(infoRes).path("data").path("reply").asText();
        assertThat(infoReply).contains("10001").contains("无已知过敏").contains("过敏")
                .doesNotContain("NONE_KNOWN");

        // 2. 患者信息：10005 有确认青霉素过敏 + 待核实头孢克洛（不得把待核实写成已确认）
        String allergyRes = chat(attending, "查看患者过敏信息", e2);
        assertThat(objectMapper.readTree(allergyRes).path("data").path("toolUsed").asText()).isEqualTo("patient_info");
        String allergyReply = objectMapper.readTree(allergyRes).path("data").path("reply").asText();
        // 只问过敏只答过敏（aspect 裁剪），状态全中文不带英文码/内部编号
        assertThat(allergyReply).contains("有过敏史").contains("青霉素").contains("头孢克洛")
                .doesNotContain("HAS_ALLERGY").doesNotContain("慢性阻塞性肺疾病");

        // 3. 患者位置：10005 住在 W01 心内科一病区 502-01 床；只问床位只答位置/住院号/在院状态，
        // 不整包转储诊断/过敏/主管医生编号，状态全中文
        String bedRes = chat(attending, "患者10005住在哪个床位", e2);
        assertThat(objectMapper.readTree(bedRes).path("data").path("toolUsed").asText()).isEqualTo("patient_info");
        String bedReply = objectMapper.readTree(bedRes).path("data").path("reply").asText();
        assertThat(bedReply).contains(DemoSeedNumbers.inpatientNo(2))
                .contains("在院")
                .contains("W01")
                .contains("心内科一病区")
                .contains("502-01")
                .contains("已占用")
                .doesNotContain("IN_HOSPITAL").doesNotContain("OCCUPIED")
                .doesNotContain("慢性阻塞性肺疾病").doesNotContain("青霉素")
                .doesNotContain("3001");

        // 3. 病历摘要：读取当前患者病历摘要（脱敏，最近 5 份）
        String emrRes = chat(attending, "读取病历摘要", e1);
        assertThat(objectMapper.readTree(emrRes).path("data").path("toolUsed").asText()).isEqualTo("patient_emr");
        String emrReply = objectMapper.readTree(emrRes).path("data").path("reply").asText();
        assertThat(emrReply).contains("社区获得性肺炎").contains("病历").contains("脱敏摘要");

        // 4. 当前有效医嘱：仅 ACTIVE 医嘱（不得混入草稿/已取消等非有效医嘱）
        String orderRes = chat(attending, "查看当前有效医嘱", e1);
        assertThat(objectMapper.readTree(orderRes).path("data").path("toolUsed").asText()).isEqualTo("patient_orders");
        String orderReply = objectMapper.readTree(orderRes).path("data").path("reply").asText();
        assertThat(orderReply).contains("头孢曲松钠").contains("心内科会诊");
        assertThat(orderReply).doesNotContain("阿托伐他汀钙片").doesNotContain("布洛芬缓释胶囊");

        // 5. 检验检查结果：来源标记中文化（演示样本）与未核实提示，并附当前危急值（状态中文化）
        String diagRes = chat(attending, "查看检验检查结果", e1);
        assertThat(objectMapper.readTree(diagRes).path("data").path("toolUsed").asText()).isEqualTo("patient_diagnostics");
        String diagReply = objectMapper.readTree(diagRes).path("data").path("reply").asText();
        assertThat(diagReply).contains("演示样本").contains("未核实").contains("风险提示")
                .contains("危急值").contains("胸部CT示肺栓塞").contains("未签收")
                .doesNotContain("PROTOTYPE_SAMPLE").doesNotContain("UNACKED");

        // 6. UNKNOWN 过敏不得显示为“过敏项：无”
        String pre = encounterId(DemoSeedNumbers.inpatientNo(4));
        String unknownRes = chat(attending, "查看患者信息", pre);
        String unknownReply = objectMapper.readTree(unknownRes).path("data").path("reply").asText();
        assertThat(unknownReply).contains("10002").contains("待核实").doesNotContain("UNKNOWN");
        assertThat(unknownReply).doesNotContain("过敏项：无");
    }

    @Test
    @DisplayName("关键词降级保持既有导航/预填优先级，同时患者工具仍可路由")
    void keywordFallbackKeepsNavigationAndPrefillPriority() throws Exception {
        String attending = loginAttending();
        String e1 = encounterId(DemoSeedNumbers.inpatientNo(1));

        String navEmr = chat(attending, "打开病历", null);
        assertThat(objectMapper.readTree(navEmr).path("data").path("toolUsed").asText()).isEqualTo("navigate");
        assertThat(objectMapper.readTree(navEmr).path("data").path("navigateTo").asText()).isEqualTo("/emr");

        String navOrders = chat(attending, "打开医嘱", null);
        assertThat(objectMapper.readTree(navOrders).path("data").path("toolUsed").asText()).isEqualTo("navigate");
        assertThat(objectMapper.readTree(navOrders).path("data").path("navigateTo").asText()).isEqualTo("/orders");

        String orderMessage = "开立长期医嘱：头孢曲松钠 2g 静脉滴注每日一次";
        String prefillOrders = chat(attending, orderMessage, null);
        com.fasterxml.jackson.databind.JsonNode prefillOrderData = objectMapper.readTree(prefillOrders).path("data");
        assertThat(prefillOrderData.path("toolUsed").asText()).isEqualTo("prefill_orders");
        assertThat(prefillOrderData.path("action").path("type").asText()).isEqualTo("prefill");
        assertThat(prefillOrderData.path("action").path("payload").path("form").asText()).isEqualTo("batch-orders");
        assertThat(prefillOrderData.path("action").path("payload").path("batchText").asText()).isEqualTo(orderMessage);
        assertThat(prefillOrderData.path("navigateTo").asText()).isEqualTo("/orders");

        String prefillAdmission = chat(attending, "整理入院申请：患者 10001 诊断肺炎", null);
        com.fasterxml.jackson.databind.JsonNode prefillAdmissionData = objectMapper.readTree(prefillAdmission).path("data");
        assertThat(prefillAdmissionData.path("toolUsed").asText()).isEqualTo("prefill_admission");
        assertThat(prefillAdmissionData.path("action").path("payload").path("form").asText()).isEqualTo("admission-create");
        assertThat(prefillAdmissionData.path("action").path("payload").path("patientId").asText()).isEqualTo("10001");
        assertThat(prefillAdmissionData.path("action").path("payload").path("preliminaryDiagnosisName").asText()).contains("肺炎");
        assertThat(prefillAdmissionData.path("navigateTo").asText()).isEqualTo("/admissions");

        String patientEmr = chat(attending, "读取病历摘要", e1);
        assertThat(objectMapper.readTree(patientEmr).path("data").path("toolUsed").asText()).isEqualTo("patient_emr");
        String patientOrders = chat(attending, "查看当前有效医嘱", e1);
        assertThat(objectMapper.readTree(patientOrders).path("data").path("toolUsed").asText()).isEqualTo("patient_orders");
        String rag = chat(attending, "青霉素过敏能用头孢吗", null);
        assertThat(objectMapper.readTree(rag).path("data").path("toolUsed").asText()).isEqualTo("search_rag_knowledge");
    }

    @Test
    @DisplayName("护士派工推荐工具仅护士长可用且动作参数与描述一致")
    void nurseAssignmentToolMatchesDescriptionAndRole() throws Exception {
        MvcResult headRes = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"HEAD_NURSE\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String headNurse = "Bearer " + objectMapper.readTree(headRes.getResponse().getContentAsString())
                .path("data").path("token").asText();
        String reply = chat(headNurse, "有新任务派给谁", null);
        com.fasterxml.jackson.databind.JsonNode data = objectMapper.readTree(reply).path("data");
        assertThat(data.path("toolUsed").asText()).isEqualTo("nurse_assignment_recommendation");
        assertThat(data.path("action").path("type").asText()).isEqualTo("prefill");
        assertThat(data.path("action").path("navigateTo").asText()).isEqualTo("/nursing");
        assertThat(data.path("action").path("payload").path("form").asText()).isEqualTo("nurse-assign");
        assertThat(data.path("action").path("payload").path("nurseId").asText()).isNotBlank();

        String attending = loginAttending();
        String nurseChat = chat(attending, "有新任务派给谁", null);
        assertThat(objectMapper.readTree(nurseChat).path("data").path("toolUsed").asText())
                .isNotEqualTo("nurse_assignment_recommendation");
    }

    @Test
    @DisplayName("会话绑定患者：跨患者复用旧 sessionId 必须开启新会话并返回 encounterId 供前端隔离")
    void sessionsAreBoundToSelectedPatient() throws Exception {
        String attending = loginAttending();
        String e1 = encounterId(DemoSeedNumbers.inpatientNo(1));
        String e2 = encounterId(DemoSeedNumbers.inpatientNo(2));

        String first = chat(attending, "你好", e1);
        String firstSessionId = objectMapper.readTree(first).path("data").path("sessionId").asText();
        assertThat(firstSessionId).isNotBlank();

        String sessionsBody = mockMvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .get("/api/inpatient/v1/ai/assistant/sessions")
                                .header("Authorization", attending))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        boolean boundE1 = false;
        for (com.fasterxml.jackson.databind.JsonNode row : objectMapper.readTree(sessionsBody).path("data")) {
            if (firstSessionId.equals(row.path("sessionId").asText())) {
                boundE1 = e1.equals(row.path("encounterId").asText());
            }
        }
        assertThat(boundE1).isTrue();

        // 携带旧患者 sessionId 但选择新患者：后端必须新建会话，不把旧患者历史带入
        String second = chat(attending, "你好", e2, firstSessionId);
        com.fasterxml.jackson.databind.JsonNode secondData = objectMapper.readTree(second).path("data");
        assertThat(secondData.path("sessionId").asText()).isNotEqualTo(firstSessionId);
        assertThat(secondData.path("history").size()).isEqualTo(2);
    }

    @Test
    @DisplayName("未选择患者给出明确提示，不存在/无权患者返回可读错误且不泄露数据")
    void assistantRequiresSelectedAccessiblePatientAndDoesNotLeak() throws Exception {
        String attending = loginAttending();

        String noPatientRes = chat(attending, "查看患者信息", null);
        assertThat(objectMapper.readTree(noPatientRes).path("data").path("toolUsed").asText()).isEqualTo("patient_info");
        String noPatientReply = objectMapper.readTree(noPatientRes).path("data").path("reply").asText();
        assertThat(noPatientReply).contains("选择患者");

        String badRes = chat(attending, "查看当前有效医嘱", "999999999");
        String badReply = objectMapper.readTree(badRes).path("data").path("reply").asText();
        assertThat(badReply).contains("无法读取");
        assertThat(badReply).doesNotContain("头孢曲松钠");
    }

    @Test
    @DisplayName("patient_info 提供临床概览：生命体征、病情变化、用药、检验检查与危急值，与工具描述一致")
    void patientInfoIncludesClinicalOverviewForSeverityQuestion() throws Exception {
        String attending = loginAttending();
        String e2 = encounterId(DemoSeedNumbers.inpatientNo(2));

        // 1. 受控工具描述必须如实说明可读取临床概览（生命体征/病情变化/用药/检验检查/危急值）
        MvcResult toolsRes = mockMvc.perform(get("/internal/inpatient/v1/ai/tools")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode tools = objectMapper.readTree(toolsRes.getResponse().getContentAsString()).path("data");
        String contextDescription = null;
        for (JsonNode tool : tools) {
            if ("get_patient_context".equals(tool.path("name").asText())) {
                contextDescription = tool.path("description").asText();
            }
        }
        assertThat(contextDescription).isNotBlank()
                .contains("生命体征")
                .contains("病情变化")
                .contains("用药")
                .contains("危急值");

        // 2. 受控工具返回 clinicalOverview：最新生命体征、近期病程、有效用药、检验检查（未核实）与危急值
        MvcResult toolRes = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_patient_context:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-clinical-overview-10005")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"encounterId\":\"" + e2 + "\",\"args\":{\"encounterId\":\"" + e2 + "\"}}"))
                .andExpect(status().isOk())
                .andReturn();
        String toolBody = toolRes.getResponse().getContentAsString();
        assertThat(toolBody).doesNotContain("周过敏");
        JsonNode result = objectMapper.readTree(toolBody).path("data").path("result");
        JsonNode overview = result.path("clinicalOverview");
        assertThat(overview.path("vitalSigns").path("available").asBoolean()).isTrue();
        assertThat(overview.path("vitalSigns").path("text").asText())
                .contains("体温 37.3℃").contains("SpO2 95%");
        assertThat(overview.path("vitalSigns").path("source").asText()).isEqualTo("EMR_PHYSICAL_EXAM");
        assertThat(overview.path("latestRecord").path("sections").path("chiefComplaint").asText())
                .contains("气促较入院时减轻");
        assertThat(overview.path("recentRecords").size()).isGreaterThanOrEqualTo(2);
        assertThat(overview.path("activeOrders").toString()).contains("异丙托溴铵");
        assertThat(overview.path("medications").toString()).contains("异丙托溴铵");
        assertThat(overview.path("diagnostics").toString()).contains("PROTOTYPE_SAMPLE").contains("false");
        assertThat(overview.path("criticalValues").toString())
                .contains("血钾").contains("6.8").contains("UNACKED");

        // 2.1 检验检查工具同样返回危急值（与描述一致，避免“检验检查+危急值”问题答未提供）
        MvcResult diagToolRes = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_diagnostic_results:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-clinical-diag-critical-10005")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"encounterId\":\"" + e2 + "\",\"args\":{\"encounterId\":\"" + e2 + "\"}}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode diagResult = objectMapper.readTree(diagToolRes.getResponse().getContentAsString())
                .path("data").path("result");
        assertThat(diagResult.path("criticalValues").toString())
                .contains("血钾").contains("6.8").contains("UNACKED");
        String diagChatRes = chat(attending, "查看检验检查结果", e2);
        assertThat(objectMapper.readTree(diagChatRes).path("data").path("toolUsed").asText())
                .isEqualTo("patient_diagnostics");
        assertThat(objectMapper.readTree(diagChatRes).path("data").path("reply").asText())
                .contains("危急值").contains("血钾").contains("6.8").contains("未签收")
                .doesNotContain("UNACKED");

        // 3. 对话问“病情严重程度”走 patient_info，模板兜底也必须给出完整临床概览且不泄露姓名
        String severityRes = chat(attending, "患者10005病情严重程度如何", e2);
        JsonNode severityData = objectMapper.readTree(severityRes).path("data");
        assertThat(severityData.path("toolUsed").asText()).isEqualTo("patient_info");
        String reply = severityData.path("reply").asText();
        assertThat(reply)
                .contains("生命体征").contains("体温 37.3℃").contains("SpO2 95%")
                .contains("病情变化").contains("气促较入院时减轻")
                .contains("当前用药").contains("异丙托溴铵")
                .contains("检验检查").contains("演示样本").contains("未核实")
                .contains("危急值").contains("血钾").contains("6.8").contains("未签收")
                .doesNotContain("PROTOTYPE_SAMPLE").doesNotContain("UNACKED")
                .doesNotContain("周过敏");
    }
}
