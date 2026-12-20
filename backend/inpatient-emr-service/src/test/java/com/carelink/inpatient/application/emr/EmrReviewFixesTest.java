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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * review-t4a-01 的冲突关闭、门诊接诊医生、DTO 与质控后退回重签。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EmrReviewFixesTest {

    private static final String UTC = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:\\d{2})";

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;

    @Test
    @DisplayName("不采纳过敏建议后再次校验不再新增冲突，并且可以签名")
    void manualCloseDoesNotRegenerateAllergyConflictAndAllowsSign() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String templateId = admissionTemplate(admin, "T4A_FIX_CLOSE", "idem-t4a-fix-close-tpl");
        String encounterId = encounter(resident, headNurse, "10005", "CLOSE", "idem-t4a-fix-close");
        String recordId = createInpatient(attending, encounterId, templateId, 1, "idem-t4a-fix-close-f02");
        JsonNode saved = saveDraft(attending, recordId, "idem-t4a-fix-close-f04", """
                {"baseVersionNo":1,"changeReason":"录入过敏史","sections":[
                  {"code":"chiefComplaint","title":"主诉","content":"发热咳嗽2天","fields":{}},
                  {"code":"allergyHistory","title":"过敏史","content":"患者否认药物过敏。","fields":{}}
                ]}
                """);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(false));
        JsonNode conflicts = conflicts(attending, recordId);
        assertThat(conflicts).hasSize(1);
        String conflictId = conflicts.get(0).path("conflictId").asText();

        mockMvc.perform(post("/api/inpatient/v1/emr-conflicts/" + conflictId + "/resolve")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-close-f17")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"applySuggestedFix":false,"note":"患者仅对某类青霉素皮试弱阳，经复核无全身过敏反应","version":%d}
                                """.formatted(saved.path("version").asLong())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resolved").value(true));

        JsonNode closed = conflicts(attending, recordId);
        assertThat(closed).hasSize(1);
        assertThat(closed.get(0).path("resolved").asBoolean()).isTrue();
        assertThat(closed.get(0).path("resolvedBy").asText()).isNotBlank();
        assertThat(closed.get(0).path("resolvedAt").asText()).matches(UTC);
        assertThat(closed.get(0).path("createdAt").asText()).matches(UTC);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true));
        assertThat(conflicts(attending, recordId)).hasSize(1);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-close-sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SIGNED"));
    }

    @Test
    @DisplayName("同科室其他医生不能为他人的挂号单建门诊病历或代签")
    void otherDoctorCannotCreateOrSignOutpatientRecord() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String templateId = outpatientTemplate(admin);
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/emr-records")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-op-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(outpatientBody(templateId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));

        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-fix-op-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(outpatientBody(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = text(created, "recordId");
        JsonNode saved = saveDraft(resident, recordId, "idem-t4a-fix-op-draft", """
                {"baseVersionNo":1,"changeReason":"门诊记录","sections":[
                  {"code":"chiefComplaint","title":"主诉","content":"活动后胸闷2天","fields":{}},
                  {"code":"assessment","title":"评估","content":"拟诊冠心病。","fields":{}}
                ]}
                """);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-op-other")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.getCode()));
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4a-fix-op-sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SIGNED"));
    }

    @Test
    @DisplayName("病历、版本、差异和签名响应使用 06 字段，时间带 UTC 偏移")
    void responseFieldsUseContractNamesAndUtcOffsets() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String templateId = admissionTemplate(admin, "T4A_FIX_DTO", "idem-t4a-fix-dto-tpl");
        String encounterId = encounter(resident, headNurse, "10001", "DTO", "idem-t4a-fix-dto");
        String recordId = createInpatient(attending, encounterId, templateId, 1, "idem-t4a-fix-dto-f02");
        JsonNode created = record(attending, recordId);
        assertThat(created.path("createdAt").asText()).matches(UTC);
        assertThat(created.path("dueAt").asText()).matches(UTC);
        assertThat(created.has("archivedAt")).isTrue();
        assertThat(created.path("archivedAt").isNull()).isTrue();
        assertThat(created.path("signedAt").isNull()).isTrue();
        assertThat(created.path("emrCategory").asText()).isEqualTo("INPATIENT");
        assertThat(created.path("version").isNumber()).isTrue();

        JsonNode saved = saveDraft(attending, recordId, "idem-t4a-fix-dto-f04", """
                {"baseVersionNo":1,"changeReason":"补字段","sections":[
                  {"code":"chiefComplaint","title":"主诉","content":"反复胸痛3天","fields":{"onsetDays":3,"confirmed":true}}
                ]}
                """);
        JsonNode version = data(mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/versions/2")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(version.has("content")).isFalse();
        assertThat(version.has("diffSegments")).isFalse();
        assertThat(version.path("sections").isArray()).isTrue();
        assertThat(version.path("sections").get(0).path("code").asText()).isEqualTo("chiefComplaint");
        assertThat(version.path("sections").get(0).path("fields").path("onsetDays").asInt()).isEqualTo(3);
        assertThat(version.has("diffSegmentsJson")).isTrue();
        assertThat(version.has("aiGenerationId")).isTrue();
        assertThat(version.path("createdBy").asText()).isNotBlank();
        assertThat(version.path("createdAt").asText()).matches(UTC);
        assertThat(version.path("contentHash").asText()).hasSize(64);

        JsonNode diff = data(mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/versions/diff")
                        .header("Authorization", attending)
                        .param("fromVersion", "1")
                        .param("toVersion", "2"))
                .andExpect(status().isOk())
                .andReturn());
        JsonNode field = find(diff.path("changes"), "fieldCode", "onsetDays");
        assertThat(field.path("changeType").asText()).isEqualTo("ADD");
        assertThat(field.path("after").isNumber()).isTrue();
        assertThat(field.path("after").asInt()).isEqualTo(3);
        assertThat(field.has("sourceRefs")).isTrue();
        JsonNode section = find(diff.path("changes"), "sectionCode", "chiefComplaint");
        assertThat(section.path("fieldCode").isNull()).isTrue();
        assertThat(section.path("after").isTextual()).isTrue();
        assertThat(section.path("after").asText()).isEqualTo("反复胸痛3天");

        JsonNode signed = data(mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-dto-sign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(signed.path("recordId").asText()).isEqualTo(recordId);
        assertThat(signed.path("versionId").asText()).isEqualTo(saved.path("currentVersionId").asText());
        assertThat(signed.path("signatureId").asText()).isNotBlank();
        assertThat(signed.path("status").asText()).isEqualTo("SIGNED");
        assertThat(signed.path("signedAt").asText()).matches(UTC);
        assertThat(signed.path("contentHash").asText()).isEqualTo(version.path("contentHash").asText());
        assertThat(record(attending, recordId).path("signedAt").asText()).matches(UTC);
    }

    @Test
    @DisplayName("质控退回后不能对已签名版本重签，保存新草稿后可以签名")
    void qcReturnRejectsResignUntilNewDraft() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String qc = token("8001", RoleCode.QC_OFFICER);
        String templateId = admissionTemplate(admin, "T4A_FIX_QC", "idem-t4a-fix-qc-tpl");
        String encounterId = encounter(resident, headNurse, "10001", "QC", "idem-t4a-fix-qc");
        String recordId = createInpatient(attending, encounterId, templateId, 1, "idem-t4a-fix-qc-f02");
        JsonNode saved = saveDraft(attending, recordId, "idem-t4a-fix-qc-f04", """
                {"baseVersionNo":1,"changeReason":"补全主诉","sections":[
                  {"code":"chiefComplaint","title":"主诉","content":"反复胸痛3天","fields":{}}
                ]}
                """);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-qc-sign1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isOk());
        long recordVersion = record(attending, recordId).path("version").asLong();
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/qc-return")
                        .header("Authorization", qc)
                        .header("Idempotency-Key", "idem-t4a-fix-qc-return")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"主诉不够具体，请补充后再签","version":%d}
                                """.formatted(recordVersion)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStage").value("RETURNED_QC"));
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-qc-resign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(saved.path("currentVersionId").asText())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.STATE_CONFLICT.getCode()));
        JsonNode revised = saveDraft(attending, recordId, "idem-t4a-fix-qc-f04b", """
                {"baseVersionNo":2,"changeReason":"按质控意见补充主诉","sections":[
                  {"code":"chiefComplaint","title":"主诉","content":"反复活动后胸痛3天","fields":{}}
                ]}
                """);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4a-fix-qc-sign2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody(revised.path("currentVersionId").asText())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SIGNED"));
    }

    @Test
    @DisplayName("未发现明确药物过敏史会被识别为过敏冲突")
    void broadDenialPhraseIsDetected() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String templateId = admissionTemplate(admin, "T4A_FIX_DENY", "idem-t4a-fix-deny-tpl");
        String encounterId = encounter(resident, headNurse, "10005", "DENY", "idem-t4a-fix-deny");
        String recordId = createInpatient(attending, encounterId, templateId, 1, "idem-t4a-fix-deny-f02");
        saveDraft(attending, recordId, "idem-t4a-fix-deny-f04", """
                {"baseVersionNo":1,"changeReason":"录入过敏史","sections":[
                  {"code":"chiefComplaint","title":"主诉","content":"发热咳嗽2天","fields":{}},
                  {"code":"allergyHistory","title":"过敏史","content":"未发现明确药物过敏史","fields":{}}
                ]}
                """);
        JsonNode validation = data(mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn());
        JsonNode issue = find(validation.path("issues"), "code", "ALLERGY_CONFLICT");
        assertThat(issue.path("severity").asText()).isEqualTo("BLOCKING");
        assertThat(issue.path("sectionCode").asText()).isEqualTo("allergyHistory");
        assertThat(issue.has("fieldCode")).isTrue();
        assertThat(issue.path("message").asText()).isNotBlank();
        assertThat(issue.path("blocking").asBoolean()).isTrue();
        assertThat(issue.has("issueCode")).isFalse();
        JsonNode conflicts = conflicts(attending, recordId);
        assertThat(conflicts).hasSize(1);
        assertThat(conflicts.get(0).path("wrongText").asText()).isEqualTo("未发现明确药物过敏史");
    }

    private String admissionTemplate(String admin, String code, String key) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "ADMISSION",
                                  "name": "T4A修复模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "required": true},
                                    {"code": "allergyHistory", "title": "过敏史", "required": false}
                                  ]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(code)))
                .andExpect(status().isCreated())
                .andReturn();
        return text(result, "templateId");
    }

    private String outpatientTemplate(String admin) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t4a-fix-op-tpl")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "T4A_FIX_OP",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "name": "T4A门诊模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "required": true},
                                    {"code": "assessment", "title": "评估", "required": true}
                                  ]},
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        return text(result, "templateId");
    }

    private String encounter(String doctor, String headNurse, String patientId, String tag, String keyPrefix) throws Exception {
        MvcResult app = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-app")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "T4A-FIX-%s"
                                }
                                """.formatted(patientId, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = text(app, "applicationId");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", keyPrefix + "-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        return text(accepted, "encounterId");
    }

    private String createInpatient(String doctor, String encounterId, String templateId, int seq, String key) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"templateId":"%s","recordType":"ADMISSION","title":"入院记录","recordDate":"2026-11-08","recordSeq":%d}
                                """.formatted(templateId, seq)))
                .andExpect(status().isCreated())
                .andReturn();
        return text(created, "recordId");
    }

    private JsonNode saveDraft(String doctor, String recordId, String key, String body) throws Exception {
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return data(saved);
    }

    private JsonNode record(String doctor, String recordId) throws Exception {
        return data(mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andReturn());
    }

    private JsonNode conflicts(String doctor, String recordId) throws Exception {
        return data(mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/conflicts")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andReturn());
    }

    private static String outpatientBody(String templateId) {
        return """
                {"patientId":"10001","templateId":"%s","recordType":"OUTPATIENT_INITIAL","title":"门诊初诊","recordDate":"2026-12-20"}
                """.formatted(templateId);
    }

    private static String signBody(String versionId) {
        return """
                {"versionId":"%s","attestation":"本人已核对病历事实并确认签字。","reviewed":true}
                """.formatted(versionId);
    }

    private JsonNode data(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private String text(MvcResult result, String field) throws Exception {
        return data(result).path(field).asText();
    }

    private static JsonNode find(JsonNode array, String field, String value) {
        for (JsonNode node : array) {
            if (value.equals(node.path(field).asText())) {
                return node;
            }
        }
        throw new AssertionError("未找到 " + field + "=" + value);
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }
}
