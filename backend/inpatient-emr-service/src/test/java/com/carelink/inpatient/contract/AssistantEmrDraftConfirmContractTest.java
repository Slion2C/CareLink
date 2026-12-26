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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 主控个人 AI 助手病历草稿确认写入闭环 + 导航结束语契约测试（严禁实现方删改断言）：
 * 1. 医生要求“把病情好转写进病历”时，AI 必须命中 draft_emr_record 并返回确认令牌，绝不直接落正式病历也不直接跳转；
 * 2. 医生在聊天内确认（可修改草稿正文）后，服务端创建 status=DRAFT、creation_source=AI_ASSISTED 的病历草稿，
 *    写入医生确认的正文内容，绝不自动签名，并返回指向该草稿的 /emr?encounterId=...&recordId=... 跳转路径；
 * 3. 同一确认令牌不可重复写入；OUTPATIENT 工作站与非医生角色（如 NURSE）严禁使用；
 * 4. 显式导航回复必须使用完成态结束语（不再是未完结的“正在为你打开”）。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AssistantEmrDraftConfirmContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String login(String role, String workstation) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\",\"workstation\":\"" + workstation + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private String demoEncounterId() {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no = '" + DemoSeedNumbers.inpatientNo(1) + "' LIMIT 1",
                Long.class);
        assertThat(id).isNotNull();
        return Long.toString(id);
    }

    @Test
    @DisplayName("医生说把病情好转写进病历：先返回草稿确认卡不直接落库，确认后才创建 DRAFT 病历草稿且写入修改正文")
    void doctorDraftsEmrInChatAndCommitsAsDraftAfterConfirm() throws Exception {
        String token = login("ATTENDING", "INPATIENT");
        String encounterId = demoEncounterId();

        Integer beforeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_record WHERE encounter_id = ?", Integer.class, Long.valueOf(encounterId));

        MvcResult chatRes = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "message", "我最近问了他的病情，他说明显好转，我想把这个写进病历里面",
                                "encounterId", encounterId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn();

        JsonNode data = objectMapper.readTree(chatRes.getResponse().getContentAsString()).path("data");
        assertThat(data.path("toolUsed").asText()).isEqualTo("draft_emr_record");
        assertThat(data.path("navigateTo").isNull() || data.path("navigateTo").asText("").isBlank()).isTrue();
        JsonNode action = data.path("action");
        String confirmToken = action.path("confirmToken").asText("");
        assertThat(confirmToken).isNotBlank();
        assertThat(action.path("payload").path("form").asText()).isEqualTo("emr-draft");
        assertThat(action.path("payload").path("draftContent").asText()).contains("好转");

        // 确认前严禁直接落库
        Integer duringCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_record WHERE encounter_id = ?", Integer.class, Long.valueOf(encounterId));
        assertThat(duringCount).isEqualTo(beforeCount);

        // 医生审阅微调草稿后确认写入
        String editedDraft = "今日查房询问患者病情，患者自诉症状较前明显好转，咳嗽减轻，精神及食欲可，继续当前方案观察。";
        MvcResult confirmRes = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/action/confirm")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "token", confirmToken,
                                "reason", editedDraft))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ok").value(true))
                .andReturn();

        JsonNode confirmData = objectMapper.readTree(confirmRes.getResponse().getContentAsString()).path("data");
        String targetNav = confirmData.path("navigateTo").asText("");
        assertThat(targetNav).startsWith("/emr?encounterId=" + encounterId + "&recordId=");

        // 校验新建病历为 DRAFT（绝不自动签名）且正文包含医生确认文本
        String recordIdStr = targetNav.substring(targetNav.indexOf("recordId=") + "recordId=".length());
        Map<String, Object> recordRow = jdbcTemplate.queryForMap(
                "SELECT status, creation_source, current_version_id FROM emr_record WHERE id = ?",
                Long.valueOf(recordIdStr));
        String statusVal = String.valueOf(recordRow.get("STATUS") != null ? recordRow.get("STATUS") : recordRow.get("status"));
        String sourceVal = String.valueOf(recordRow.get("CREATION_SOURCE") != null
                ? recordRow.get("CREATION_SOURCE") : recordRow.get("creation_source"));
        Object versionId = recordRow.get("CURRENT_VERSION_ID") != null
                ? recordRow.get("CURRENT_VERSION_ID") : recordRow.get("current_version_id");
        assertThat(statusVal).isEqualTo("DRAFT");
        assertThat(sourceVal).isEqualTo("AI_ASSISTED");

        String contentJson = jdbcTemplate.queryForObject(
                "SELECT content_json FROM emr_record_version WHERE id = ?", String.class, versionId);
        assertThat(contentJson).contains("症状较前明显好转");

        // 二次重复确认必须被拒绝，且不会再多建一条病历
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/action/confirm")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("token", confirmToken))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ok").value(false));

        Integer afterCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_record WHERE encounter_id = ?", Integer.class, Long.valueOf(encounterId));
        assertThat(afterCount).isEqualTo(beforeCount + 1);
    }

    @Test
    @DisplayName("非医生角色与门诊工作站严禁触发住院病历草稿写入；显式导航回复为完成态结束语")
    void roleAndWorkstationIsolationAndFinishedNavigationReply() throws Exception {
        String nurseToken = login("NURSE", "INPATIENT");
        String encounterId = demoEncounterId();

        // 护士不能触发 draft_emr_record
        MvcResult nurseRes = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", nurseToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "message", "把这个病情好转写进病历里面",
                                "encounterId", encounterId))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode nurseData = objectMapper.readTree(nurseRes.getResponse().getContentAsString()).path("data");
        assertThat(nurseData.path("action").path("confirmToken").asText("")).isBlank();

        // 显式导航回复使用完成态结束语而非“正在为你打开”
        String doctorToken = login("ATTENDING", "INPATIENT");
        MvcResult navRes = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", doctorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"打开电子病历\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode navData = objectMapper.readTree(navRes.getResponse().getContentAsString()).path("data");
        assertThat(navData.path("navigateTo").asText()).isEqualTo("/emr");
        assertThat(navData.path("reply").asText()).contains("已为你打开").doesNotContain("正在为你打开");

        // 门诊工作站不能触发住院病历草稿
        String opToken = login("ATTENDING", "OUTPATIENT");
        MvcResult opRes = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", opToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"把病情好转写进病历里面\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode opData = objectMapper.readTree(opRes.getResponse().getContentAsString()).path("data");
        assertThat(opData.path("action").path("confirmToken").asText("")).isBlank();
    }
}
