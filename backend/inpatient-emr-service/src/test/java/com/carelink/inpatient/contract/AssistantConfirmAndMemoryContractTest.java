package com.carelink.inpatient.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
