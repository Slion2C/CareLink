package com.carelink.inpatient.contract;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 主控回归契约测试：演示种子中 PENDING_SIGN（待主治签审）的首次病程记录当前版本必须为 DRAFT，
 * 主任/主治医师可直接带放行说明完成签名，不再报「当前版本不是草稿」。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DemoPendingSignSeedSignableContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("孙降级待主治签审的首次病程记录版本为 DRAFT 且主任医师可直接签名通过")
    void seededPendingSignFirstCourseMustBeSignableByChief() throws Exception {
        // mock 端点须 ADMIN 鉴权（未鉴权 401、业务角色 403）。
        MvcResult adminLoginRes = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String adminToken = "Bearer " + objectMapper.readTree(adminLoginRes.getResponse().getContentAsString())
                .path("data").path("token").asText();
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset")
                        .header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        MvcResult loginRes = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"CHIEF\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = "Bearer " + objectMapper.readTree(loginRes.getResponse().getContentAsString())
                .path("data").path("token").asText();

        Long recordId = jdbcTemplate.queryForObject(
                "SELECT id FROM emr_record WHERE status = 'PENDING_SIGN' AND record_type = 'FIRST_COURSE' ORDER BY id DESC LIMIT 1",
                Long.class
        );
        assertThat(recordId).isNotNull();
        Long versionId = jdbcTemplate.queryForObject(
                "SELECT current_version_id FROM emr_record WHERE id = ?",
                Long.class, recordId
        );
        assertThat(versionId).isNotNull();
        String versionStatus = jdbcTemplate.queryForObject(
                "SELECT version_status FROM emr_record_version WHERE id = ?",
                String.class, versionId
        );
        assertThat(versionStatus).isEqualTo("DRAFT");

        String signBody = """
                {
                  "versionId": "%d",
                  "attestation": "已核对病历内容并确认签名",
                  "reviewed": true,
                  "overrideReason": "已核对病情与过敏状态，超期补签放行"
                }
                """.formatted(versionId);
        MvcResult signRes = mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "sign-pending-first-course-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn();
        JsonNode signedData = objectMapper.readTree(signRes.getResponse().getContentAsString()).path("data");
        assertThat(signedData.path("signatureId").asText()).isNotBlank();
    }
}
