package com.carelink.inpatient.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 助手聊天内确认与长期记忆编辑契约：令牌无效/跨用户不执行；
 * 记忆可查/改/删且改不存在条目返回 false；PATIENT 角色不能使用助手。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AssistantConfirmAndMemoryContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String login(String role) throws Exception {
        String body = "PATIENT".equals(role)
                ? "{\"role\":\"PATIENT\"}"
                : "{\"role\":\"" + role + "\",\"workstation\":\"INPATIENT\"}";
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("确认令牌无效时不执行并返回可读失败")
    void confirmWithInvalidTokenFails() throws Exception {
        String token = login("HEAD_NURSE");
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/action/confirm")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"not-exist\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ok").value(false));
    }

    @Test
    @DisplayName("记忆编辑：改不存在条目返回 false，删除不存在条目返回 false")
    void memoryEditMissingEntryReturnsFalse() throws Exception {
        String token = login("ATTENDING");
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/memory/update")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldEntry\":\"不存在的记忆\",\"newEntry\":\"新记忆\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(false));
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/memory/delete")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldEntry\":\"不存在的记忆\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(false));
        mockMvc.perform(get("/api/inpatient/v1/ai/assistant/memory")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @DisplayName("长期记忆写入脱敏：患者姓名/床号/住院号不进记忆，存量条目读取时扫描清理")
    void memoryWriteAndStockAreSanitized() throws Exception {
        String token = login("HEAD_NURSE");
        // 存量：旧版本写入的含姓名/床号/住院号条目（demo_head_nurse=90006）
        jdbcTemplate.update("INSERT INTO assistant_memory (user_id, entry) VALUES (?, ?)",
                "90006", "[2026-12-20·主题] 会话《患者孙降级在301-01床》要点：记住孙降级住院号ZY20260001的过敏情况C组标记");
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"记住患者孙降级在301-01床，住院号ZY20260002，以后都先核对过敏史C组标记\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(get("/api/inpatient/v1/ai/assistant/memory")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn();
        String body = res.getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(body)
                .doesNotContain("孙降级").doesNotContain("301-01")
                .doesNotContain("ZY20260001").doesNotContain("ZY20260002");
        // 存量 DB 行已被回写清理，而非仅展示层遮挡
        Integer dirty = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM assistant_memory WHERE user_id='90006' AND entry LIKE '%孙降级%'",
                Integer.class);
        org.assertj.core.api.Assertions.assertThat(dirty).isZero();
    }

    @Test
    @DisplayName("派工聊天内确认：多项未分派/描述不命中标题也给确认卡，确认执行且令牌一次性")
    void dispatchChatConfirmCardIssuedAndExecutable() throws Exception {
        String token = login("HEAD_NURSE");
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"新来一个派工任务，派给谁合适？\"}"))
                .andExpect(status().isOk())
                .andReturn();
        var action = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("action");
        String confirmToken = action.path("confirmToken").asText("");
        org.assertj.core.api.Assertions.assertThat(confirmToken).isNotBlank();
        org.assertj.core.api.Assertions.assertThat(action.path("confirmSummary").asText())
                .contains("指派给");
        // 预填跳转与确认卡并存
        org.assertj.core.api.Assertions.assertThat(action.path("navigateTo").asText())
                .isEqualTo("/nursing");
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/action/confirm")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + confirmToken + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ok").value(true));
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/action/confirm")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + confirmToken + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ok").value(false));
    }

    @Test
    @DisplayName("PATIENT 角色不能使用助手对话与记忆")
    void patientCannotUseAssistant() throws Exception {
        String token = login("PATIENT");
        mockMvc.perform(post("/api/inpatient/v1/ai/assistant/chat")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"你好\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/ai/assistant/memory")
                        .header("Authorization", token))
                .andExpect(status().isForbidden());
    }
}
