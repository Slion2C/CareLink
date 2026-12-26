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
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 电子病历模块本地演示 mock 病历契约测试：
 * 本地演示种子必须为演示在院患者 种子住院号 1 预置至少 3 份住院电子病历
 * （已签名入院记录 + 草稿首次病程记录 + 草稿日常病程记录），
 * 且演示住院医师登录后可通过正常 EMR API 列表/详情/版本读取展示。
 * 严禁编码实现方删改断言。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DemoMockEmrRecordsContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String loginDemoResident() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"RESIDENT\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("演示住院患者 种子住院号 1 预置 mock 住院病历列表、详情与版本可读")
    void demoInpatientMockEmrRecordsAreListedAndReadable() throws Exception {
        String token = loginDemoResident();
        Long encounterId = jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no = '" + DemoSeedNumbers.inpatientNo(1) + "'", Long.class);
        assertThat(encounterId).isNotNull();

        MvcResult listRes = mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", token)
                        .param("page", "1")
                        .param("size", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.items.length()", greaterThanOrEqualTo(3)))
                .andExpect(jsonPath("$.data.items[*].title", hasItem("入院记录（社区获得性肺炎）")))
                .andExpect(jsonPath("$.data.items[*].title", hasItem("首次病程记录")))
                .andExpect(jsonPath("$.data.items[*].title", hasItem("日常病程记录（入院第3天）")))
                .andExpect(jsonPath("$.data.items[*].status", hasItem("SIGNED")))
                .andExpect(jsonPath("$.data.items[*].status", hasItem("DRAFT")))
                .andExpect(jsonPath("$.data.items[*].emrCategory", hasItem("INPATIENT")))
                .andReturn();

        JsonNode items = objectMapper.readTree(listRes.getResponse().getContentAsString())
                .path("data").path("items");
        String admissionId = null;
        String firstCourseId = null;
        String dailyCourseId = null;
        int signedCount = 0;
        int draftCount = 0;
        for (JsonNode item : items) {
            String title = item.path("title").asText();
            if ("入院记录（社区获得性肺炎）".equals(title)) {
                admissionId = item.path("recordId").asText();
                assertThat(item.path("status").asText()).isEqualTo("SIGNED");
            }
            if ("首次病程记录".equals(title)) {
                firstCourseId = item.path("recordId").asText();
                assertThat(item.path("status").asText()).isEqualTo("DRAFT");
            }
            if ("日常病程记录（入院第3天）".equals(title)) {
                dailyCourseId = item.path("recordId").asText();
                assertThat(item.path("status").asText()).isEqualTo("DRAFT");
            }
            if ("SIGNED".equals(item.path("status").asText())) {
                signedCount++;
            }
            if ("DRAFT".equals(item.path("status").asText())) {
                draftCount++;
            }
            assertThat(item.path("encounterId").asText()).isEqualTo(Long.toString(encounterId));
            assertThat(item.path("patientId").asText()).isEqualTo("10001");
        }
        assertThat(admissionId).isNotBlank();
        assertThat(firstCourseId).isNotBlank();
        assertThat(dailyCourseId).isNotBlank();
        assertThat(signedCount).isGreaterThanOrEqualTo(1);
        assertThat(draftCount).isGreaterThanOrEqualTo(2);

        // 入院记录详情：已签名且包含主诉/现病史/诊断等章节
        MvcResult detailRes = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + admissionId)
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recordId", is(admissionId)))
                .andExpect(jsonPath("$.data.emrCategory", is("INPATIENT")))
                .andExpect(jsonPath("$.data.status", is("SIGNED")))
                .andReturn();
        assertThat(detailRes.getResponse().getContentAsString()).contains("社区获得性肺炎");

        MvcResult versionsRes = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + admissionId + "/versions")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode versions = objectMapper.readTree(versionsRes.getResponse().getContentAsString()).path("data");
        assertThat(versions.size()).isGreaterThanOrEqualTo(1);
        JsonNode sections = versions.get(versions.size() - 1).path("sections");
        assertThat(sections.size()).isGreaterThanOrEqualTo(4);
        assertThat(versionsRes.getResponse().getContentAsString()).contains("咳嗽");

        // 草稿病程记录详情：DRAFT 可被住院医师编辑
        MvcResult draftRes = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + dailyCourseId)
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("DRAFT")))
                .andReturn();
        assertThat(draftRes.getResponse().getContentAsString()).contains("日常病程记录");

        // 草稿首次病程记录版本可读
        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + firstCourseId + "/versions")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(1)));
    }
}
