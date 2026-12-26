package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubAiPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AiPastHistorySynthesisUnitTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private StubAiPort aiPort;

    @AfterEach
    void cleanup() {
        reset(aiPort);
        SecurityContextHolder.clearContext();
    }

    private String login(String role, String workstation) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\",\"workstation\":\"" + workstation + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    private String loginAttendingOutpatient() throws Exception {
        return login("ATTENDING", "OUTPATIENT");
    }

    @Test
    void usesAiDraftTextAndRedactsSecretsWhenAiReturnsStructuredDraft() throws Exception {
        ObjectNode output = objectMapper.createObjectNode();
        output.putArray("warnings");
        output.put("draftText", "既往高血压病史5年；患者张心内 13812345678 规律复诊。");
        doReturn(new AiPort.AiStructuredResponse(
                "req-past-history-ai",
                "clinical-ai-v9",
                "v1",
                output
        )).when(aiPort).structured(any());

        String token = loginAttendingOutpatient();
        MvcResult result = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "unit-fc-ai-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.synthesisMode", is("AI_FUNCTION_CALLING")))
                .andExpect(jsonPath("$.data.result.modelVersion", is("clinical-ai-v9")))
                .andExpect(jsonPath("$.data.result.degradedReason", nullValue()))
                .andExpect(jsonPath("$.data.result.allergyStatus", is("NONE_KNOWN")))
                .andReturn();

        JsonNode payload = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("result");
        String suggested = payload.path("suggestedPastHistory").asText();
        assertThat(suggested).contains("既往高血压").contains("[REDACTED]").contains("[REDACTED_PHONE]");
        assertThat(suggested).doesNotContain("张心内").doesNotContain("13812345678");
        assertThat(payload.path("sources").size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void fallsBackToDeterministicExtractionWhenAiThrows() throws Exception {
        doThrow(new DomainExceptions.ExternalServiceException("AI 暂不可用"))
                .when(aiPort).structured(any());

        String token = loginAttendingOutpatient();
        MvcResult result = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "unit-fc-ai-fallback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60001\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.synthesisMode", is("FALLBACK_EXTRACTION")))
                .andExpect(jsonPath("$.data.result.modelVersion", nullValue()))
                .andExpect(jsonPath("$.data.result.allergyStatus", is("NONE_KNOWN")))
                .andReturn();

        JsonNode payload = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("result");
        assertThat(payload.path("degradedReason").asText()).isNotBlank();
        assertThat(payload.path("suggestedPastHistory").asText())
                .contains("高血压").contains("阑尾").contains("糖尿病").contains("无已知");
        assertThat(payload.path("sources").size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void outpatientOnlyPatientIdIsRejectedForChiefEvenWhenInpatientRecordExists() throws Exception {
        // 演示数据存在同科室住院记录 IP-20261223-1001（admittingDepartmentId=1001），门诊 CHIEF 仅传 patientId 必须被拒。
        String chiefOp = login("CHIEF", "OUTPATIENT");
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", chiefOp)
                        .header("Idempotency-Key", "unit-fc-chief-patient-only")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(50003)));

        // INPATIENT 轨道纯 patientId 既有兼容保持可用
        String attendingIp = login("ATTENDING", "INPATIENT");
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", attendingIp)
                        .header("Idempotency-Key", "unit-fc-inpatient-patient-only")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"patientId\":\"10001\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")));
    }

    @Test
    void cancelledRegistrationIsRejectedForOutpatientHistoryAccess() throws Exception {
        String token = loginAttendingOutpatient();
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "unit-fc-cancelled-registration")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"50099\",\"patientId\":\"10001\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(50003)));
    }

    @Test
    void rejectsAiDraftContainingPendingAllergenAndDoesNotSendWarningsToAi() throws Exception {
        ObjectNode output = objectMapper.createObjectNode();
        output.putArray("warnings");
        output.put("draftText", "既往支气管哮喘病史4年；过敏史：青霉素过敏，头孢克洛待核实。");
        doReturn(new AiPort.AiStructuredResponse(
                "req-past-history-pending",
                "clinical-ai-v9",
                "v1",
                output
        )).when(aiPort).structured(any());

        String token = loginAttendingOutpatient();
        MvcResult result = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "unit-fc-ai-pending-reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60004\",\"patientId\":\"10005\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.allergyStatus", is("HAS_ALLERGY")))
                .andExpect(jsonPath("$.data.result.synthesisMode", is("FALLBACK_EXTRACTION")))
                .andReturn();

        JsonNode payload = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("result");
        assertThat(payload.path("degradedReason").asText()).contains("头孢克洛");
        String suggested = payload.path("suggestedPastHistory").asText();
        assertThat(suggested).contains("哮喘").contains("青霉素").doesNotContain("头孢克洛");
        assertThat(payload.path("warnings").toString()).contains("头孢克洛");

        ArgumentCaptor<AiPort.AiStructuredRequest> captor = ArgumentCaptor.forClass(AiPort.AiStructuredRequest.class);
        verify(aiPort).structured(captor.capture());
        JsonNode input = captor.getValue().input();
        assertThat(input.has("warnings")).isFalse();
        assertThat(input.toString()).doesNotContain("头孢克洛").doesNotContain("待核实");
        assertThat(input.path("allergyStatus").asText()).isEqualTo("HAS_ALLERGY");
        assertThat(input.path("confirmedAllergyFacts").toString()).contains("青霉素");
        assertThat(input.path("sources").size()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void rejectsAiNoAllergyClaimWhenAllergyUnknownButSignedHistoryExists() throws Exception {
        long recordId = 987654331L;
        long versionId = 987654332L;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String contentJson = "{\"sections\":[{\"code\":\"pastHistory\",\"title\":\"既往史\",\"content\":\"既往偏头痛病史3年。\"}]}";
        jdbcTemplate.update(
                "INSERT INTO emr_record (id, record_no, encounter_id, patient_id, emr_category, registration_id, record_type, title, record_date, record_seq, template_id, template_version, author_doctor_id, department_id, status, creation_source, version, created_by, updated_by, created_at, updated_at) " +
                        "VALUES (?, 'EMR-UNIT-SIGNED-10002', NULL, 10002, 'OUTPATIENT', 60002, 'OUTPATIENT_INITIAL', '门诊历史病历', DATE '2026-12-01', 1, 0, '1.0', 3001, 1001, 'SIGNED', 'MANUAL', 0, 90003, 90003, ?, ?)",
                recordId, now, now);
        jdbcTemplate.update(
                "INSERT INTO emr_record_version (id, record_id, version_no, content_json, plain_text, content_hash, source, version_status, created_by, created_at) " +
                        "VALUES (?, ?, 1, ?, '既往史：既往偏头痛病史3年。', 'unit-hash-unknown', 'MANUAL', 'SIGNED', 90003, ?)",
                versionId, recordId, contentJson, now);
        jdbcTemplate.update("UPDATE emr_record SET current_version_id = ? WHERE id = ?", versionId, recordId);

        ObjectNode output = objectMapper.createObjectNode();
        output.putArray("warnings");
        output.put("draftText", "既往偏头痛病史3年；无已知药物及食物过敏史。");
        doReturn(new AiPort.AiStructuredResponse(
                "req-past-history-unknown",
                "clinical-ai-v9",
                "v1",
                output
        )).when(aiPort).structured(any());

        String token = loginAttendingOutpatient();
        MvcResult result = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "unit-fc-ai-unknown-reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"registrationId\":\"60002\",\"patientId\":\"10002\",\"synthesizePastHistory\":\"true\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.allergyStatus", is("UNKNOWN")))
                .andExpect(jsonPath("$.data.result.synthesisMode", is("FALLBACK_EXTRACTION")))
                .andReturn();

        JsonNode payload = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("result");
        assertThat(payload.path("degradedReason").asText()).isNotBlank();
        String suggested = payload.path("suggestedPastHistory").asText();
        assertThat(suggested).contains("偏头痛").doesNotContain("无已知").doesNotContain("无过敏");
        assertThat(payload.path("warnings").toString()).contains("过敏史尚未核实");
        assertThat(payload.path("sources").size()).isEqualTo(1);
    }
}
