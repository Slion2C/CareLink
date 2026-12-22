package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 问诊「既往史」AI Function Calling（K-02 get_emr_history）红灯契约测试（严禁编码实现方删改断言）：
 * 1. 复用既有受控工具 get_emr_history（保持 12 工具与 151 正式业务端点不变），支持 registrationId 与 synthesizePastHistory；
 * 2. 双工作站严格隔离：OUTPATIENT 放行 get_emr_history 但禁传 encounterId（403），INPATIENT 禁传 registrationId（403），
 *    跨医生挂号 403，住院专属工具继续 403；
 * 3. 事实不虚构红线：仅采信 SIGNED/ARCHIVED 历史病历（排除 DRAFT/VOID）、区分 CONFIRMED 与 PENDING 过敏项、
 *    UNKNOWN 过敏与零历史病历绝不编造“无过敏/体健”，审计必落 ai_tool_call。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class PastHistoryFunctionCallingContractTest {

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

    @Test
    @DisplayName("get_emr_history 支持门诊 Function Calling 既往史提取、双工作站隔离、已签病历与过敏红线")
    void outpatientCanCallGetEmrHistoryAndSynthesizePastHistoryWithSafetyRedLines() throws Exception {
        String attendingOp = login("ATTENDING", "OUTPATIENT");
        String chiefOp = login("CHIEF", "OUTPATIENT");
        String attendingIp = login("ATTENDING", "INPATIENT");

        // 1. 12 工具列表不变，且 get_emr_history schema 声明 registrationId / synthesizePastHistory
        MvcResult toolsRes = mockMvc.perform(get("/internal/inpatient/v1/ai/tools")
                        .header("Authorization", attendingIp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(12)))
                .andReturn();
        JsonNode tools = objectMapper.readTree(toolsRes.getResponse().getContentAsString()).path("data");
        JsonNode emrHistoryTool = null;
        for (JsonNode tool : tools) {
            if ("get_emr_history".equals(tool.path("name").asText())) {
                emrHistoryTool = tool;
                break;
            }
        }
        assertThat(emrHistoryTool).isNotNull();
        JsonNode props = emrHistoryTool.path("inputSchema").path("properties");
        assertThat(props.has("registrationId")).isTrue();
        assertThat(props.has("synthesizePastHistory")).isTrue();

        // 2. 双工作站双向隔离与跨医生拦截
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-fc-op-enc-deny")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"encounterId\":\"1001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingIp)
                        .header("Idempotency-Key", "idem-fc-ip-reg-deny")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", chiefOp)
                        .header("Idempotency-Key", "idem-fc-cross-doc-deny")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_bed_candidates:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-fc-bed-deny")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"encounterId\":\"1\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 3. 患者 10001（60001，2 份历史已签名病历 + NONE_KNOWN 过敏）：提取既往史并落 ai_tool_call 审计
        MvcResult r10001 = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-fc-10001-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.toolName", is("get_emr_history")))
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")))
                .andExpect(jsonPath("$.data.toolCallId", notNullValue()))
                .andExpect(jsonPath("$.data.result.patientId", is("10001")))
                .andExpect(jsonPath("$.data.result.allergyStatus", is("NONE_KNOWN")))
                .andExpect(jsonPath("$.data.result.sources.length()", greaterThanOrEqualTo(2)))
                .andReturn();
        JsonNode d10001 = objectMapper.readTree(r10001.getResponse().getContentAsString()).path("data");
        String draft10001 = d10001.path("result").path("suggestedPastHistory").asText();
        assertThat(draft10001).contains("高血压").contains("阑尾").contains("糖尿病").contains("无已知");
        assertThat(d10001.path("result").path("synthesisMode").asText())
                .isIn("AI_FUNCTION_CALLING", "FALLBACK_EXTRACTION");
        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_tool_call WHERE id = ?",
                Integer.class,
                Long.parseLong(d10001.path("toolCallId").asText()));
        assertThat(auditCount).isEqualTo(1);

        // 省略 patientId 仅传 registrationId 亦能自动解析患者并成功
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-fc-10001-reg-only")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.patientId", is("10001")));

        // 4. 患者 10005（60004，哮喘历史已签病历 + 青霉素 CONFIRMED + 头孢克洛 PENDING）
        MvcResult r10005 = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-fc-10005-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60004\",\"patientId\":\"10005\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.allergyStatus", is("HAS_ALLERGY")))
                .andReturn();
        JsonNode res10005 = objectMapper.readTree(r10005.getResponse().getContentAsString())
                .path("data").path("result");
        String draft10005 = res10005.path("suggestedPastHistory").asText();
        assertThat(draft10005).contains("哮喘").contains("青霉素");
        assertThat(draft10005).doesNotContain("头孢克洛");
        String warnings10005 = res10005.path("warnings").toString();
        assertThat(warnings10005).contains("头孢克洛");

        // 5. 患者 10002（60002，零历史病历 + UNKNOWN 过敏）：绝不编造既往史与“无过敏”
        MvcResult r10002 = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-fc-10002-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60002\",\"patientId\":\"10002\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.allergyStatus", is("UNKNOWN")))
                .andExpect(jsonPath("$.data.result.sources", hasSize(0)))
                .andReturn();
        JsonNode res10002 = objectMapper.readTree(r10002.getResponse().getContentAsString())
                .path("data").path("result");
        assertThat(res10002.path("suggestedPastHistory").asText()).isEmpty();
        assertThat(res10002.path("warnings").size()).isGreaterThanOrEqualTo(1);

        // 6. 未签名 DRAFT 病历严禁进入 suggestedPastHistory 与 sources
        long draftRecordId = 987654321L;
        long draftVersionId = 987654322L;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbcTemplate.update(
                "INSERT INTO emr_record (id, record_no, encounter_id, patient_id, emr_category, registration_id, record_type, title, record_date, record_seq, template_id, template_version, author_doctor_id, department_id, status, current_version_id, creation_source, version, created_by, updated_by, created_at, updated_at) " +
                        "VALUES (?, 'EMR-TEST-DRAFT-10002', NULL, 10002, 'OUTPATIENT', 60002, 'OUTPATIENT_INITIAL', '未签名草稿', ?, 1, 0, '1.0', 3001, 1001, 'DRAFT', ?, 'MANUAL', 0, 90003, 90003, ?, ?)",
                draftRecordId, LocalDate.now(), draftVersionId, now, now);
        jdbcTemplate.update(
                "INSERT INTO emr_record_version (id, record_id, version_no, content_json, plain_text, content_hash, source, version_status, created_by, created_at) " +
                        "VALUES (?, ?, 1, '{\"sections\":[{\"code\":\"pastHistory\",\"title\":\"既往史\",\"content\":\"伪造未签名疾病XYZ\"}]}', '既往史：伪造未签名疾病XYZ', 'hash-draft-test', 'MANUAL', 'ACTIVE', 90003, ?)",
                draftVersionId, draftRecordId, now);

        MvcResult r10002AfterDraft = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-fc-10002-draft-excluded")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60002\",\"patientId\":\"10002\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode resAfterDraft = objectMapper.readTree(r10002AfterDraft.getResponse().getContentAsString())
                .path("data").path("result");
        assertThat(resAfterDraft.path("suggestedPastHistory").asText()).doesNotContain("伪造未签名疾病XYZ");
        assertThat(resAfterDraft.path("sources").size()).isZero();
    }
}
