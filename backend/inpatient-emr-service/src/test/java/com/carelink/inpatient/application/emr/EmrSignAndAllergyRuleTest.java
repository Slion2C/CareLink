package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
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

import java.time.Duration;
import java.util.Set;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 住院主治直签、住院医师必须先提交审签，以及过敏服务降级为 WARNING。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EmrSignAndAllergyRuleTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;

    @Test
    @DisplayName("主治医师自拟住院病历可直签，住院医师在提交审签前签名被拒绝")
    void attendingDirectSignAndResidentMustSubmitFirst() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String templateId = template(admin, "T4A_RULE_SIGN", "idem-t4a-rule-tpl");
        String encounterId = encounter(resident, headNurse, "10001", "RULE", "idem-t4a-rule");

        MvcResult attendingRecord = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-rule-att-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(templateId, 1)))
                .andExpect(status().isCreated())
                .andReturn();
        String attendingRecordId = text(attendingRecord, "recordId");
        MvcResult attendingDraft = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + attendingRecordId + "/draft")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-rule-att-draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody()))
                .andExpect(status().isOk())
                .andReturn();
        String attendingVersionId = text(attendingDraft, "currentVersionId");
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + attendingRecordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-rule-att-sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(attendingVersionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")));

        MvcResult residentRecord = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-rule-res-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(templateId, 2)))
                .andExpect(status().isCreated())
                .andReturn();
        String residentRecordId = text(residentRecord, "recordId");
        MvcResult residentDraft = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + residentRecordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-rule-res-draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode saved = objectMapper.readTree(residentDraft.getResponse().getContentAsString()).path("data");
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + residentRecordId + "/sign")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-rule-res-sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + residentRecordId + "/submit-review")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-rule-res-submit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + saved.path("version").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PENDING_SIGN")));
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + residentRecordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-rule-res-att-sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")));
    }

    @Test
    @DisplayName("患者 10004 过敏服务失败时 F-09 返回 WARNING，不返回 500，也不伪装成无过敏")
    void allergyServiceFailureDegradesToWarning() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String templateId = template(admin, "T4A_RULE_ALG", "idem-t4a-alg-tpl");
        String encounterId = encounter(resident, headNurse, "10004", "ALG", "idem-t4a-alg");
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-alg-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(templateId, 1)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = text(created, "recordId");
        mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-alg-draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody()))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid", is(true)))
                .andExpect(jsonPath("$.data.warningCount", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.blockingCount", is(0)))
                .andExpect(jsonPath("$.data.issues[*].code", hasItem("ALLERGY_SERVICE_UNAVAILABLE")))
                .andExpect(jsonPath("$.data.issues[*].severity", hasItem("WARNING")));

        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/conflicts")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(0)));
    }

    private String template(String admin, String code, String key) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "ADMISSION",
                                  "name": "T4A规则模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [{"code": "chiefComplaint", "title": "主诉", "required": true}]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(code)))
                .andExpect(status().isCreated())
                .andReturn();
        return text(result, "templateId");
    }

    private String encounter(String doctor, String headNurse, String patientId, String tag, String keyPrefix) throws Exception {
        MvcResult app = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "T4A-%s"
                                }
                                """.formatted(patientId, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = text(app, "applicationId");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", keyPrefix + "-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        return text(accepted, "encounterId");
    }

    private static String createBody(String templateId, int seq) {
        return """
                {"templateId":"%s","recordType":"ADMISSION","title":"入院记录","recordDate":"2026-11-04","recordSeq":%d}
                """.formatted(templateId, seq);
    }

    private static String draftBody() {
        return """
                {"baseVersionNo":1,"changeReason":"补全主诉","sections":[{"code":"chiefComplaint","title":"主诉","content":"反复胸痛3天","fields":{}}]}
                """;
    }

    private static String signBody(String versionId) {
        return """
                {"versionId":"%s","attestation":"本人已核对病历事实并确认签字。","reviewed":true}
                """.formatted(versionId);
    }

    private String text(MvcResult result, String field) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path(field).asText();
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }
}
