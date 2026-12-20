package com.carelink.inpatient.contract;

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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T4A 模块 F（F-01~F-07, F-10~F-11, F-14~F-15）住院病历不可变版本、Diff、三级审签、修订与质控退回契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EmrCoreLifecycleContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String tokenFor(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String createAdmissionTemplate(String adminToken, String code) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-emr-tpl-" + code)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "ADMISSION",
                                  "name": "心内科标准入院记录模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "主诉", "required": true},
                                      {"code": "presentIllness", "title": "现病史", "required": true},
                                      {"code": "allergyHistory", "title": "过敏史", "required": false}
                                    ]
                                  },
                                  "defaultContent": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "主诉", "content": "", "fields": {}},
                                      {"code": "presentIllness", "title": "现病史", "content": "", "fields": {}}
                                    ]
                                  },
                                  "status": "ACTIVE"
                                }
                                """.formatted(code)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("templateId").asText();
    }

    private String createInpatientEncounter(String doctor, String headNurse, String patientId, String tag) throws Exception {
        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-emr-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "preliminaryDiagnosisCode": "I20.0",
                                  "preliminaryDiagnosisName": "不稳定型心绞痛",
                                  "admissionReason": "反复胸痛需住院治疗"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-emr-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-emr-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
    }

    @Test
    @DisplayName("住院病历全链路：不可变版本与 Diff、三级审签权限硬隔离（禁 ADMIN/RESIDENT 签字）、已签名不可原地改写、F-11 修订生新版本与 F-15 质控退回旧归档 SUPERSEDED")
    void inpatientEmrVersioningSignImmutabilityAmendAndQcReturn() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String resident = tokenFor("2001", RoleCode.RESIDENT);
        String attending = tokenFor("2003", RoleCode.ATTENDING);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        String qcOfficer = tokenFor("8001", RoleCode.QC_OFFICER);

        String templateId = createAdmissionTemplate(admin, "TPL_EMR_CORE_1");
        String encounterId = createInpatientEncounter(resident, headNurse, "10001", "CORE1");

        // F-02 创建住院病历草稿 -> 201, version 1 自动生成
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-f02-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateId": "%s",
                                  "recordType": "ADMISSION",
                                  "title": "入院记录",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.status", is("DRAFT")))
                .andExpect(jsonPath("$.data.reviewStage", is("RESIDENT_DRAFT")))
                .andExpect(jsonPath("$.data.emrCategory", is("INPATIENT")))
                .andExpect(jsonPath("$.data.currentVersionId", notNullValue()))
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data");
        String recordId = created.path("recordId").asText();
        String v1Id = created.path("currentVersionId").asText();

        // F-04 传错 baseVersionNo -> 乐观锁冲突 409 / 50007
        String draftBody = """
                {
                  "baseVersionNo": 1,
                  "changeReason": "补全主诉与现病史",
                  "sections": [
                    {"code": "chiefComplaint", "title": "主诉", "content": "反复胸痛3天加重6小时", "fields": {"durationHours": 72}},
                    {"code": "presentIllness", "title": "现病史", "content": "患者3天前活动后出现胸骨后闷痛，休息可缓解。", "fields": {}},
                    {"code": "allergyHistory", "title": "过敏史", "content": "未发现明确药物过敏史", "fields": {}}
                  ]
                }
                """;
        mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-f04-badver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody.replace("\"baseVersionNo\": 1", "\"baseVersionNo\": 99")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // F-04 正常保存草稿 -> 生成不可变 v2，currentVersionId 变化
        MvcResult saveRes = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-f04-v2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersionId", not(v1Id)))
                .andReturn();
        JsonNode saved = objectMapper.readTree(saveRes.getResponse().getContentAsString()).path("data");
        String v2Id = saved.path("currentVersionId").asText();
        long recordVersionAfterSave = saved.path("version").asLong();

        // F-05/F-06/F-07 版本列表、指定版本（含 SHA-256 contentHash）与 Diff
        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/versions")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(2)));

        MvcResult v2Res = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/versions/2")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionNo", is(2)))
                .andExpect(jsonPath("$.data.basedOnVersionId", is(v1Id)))
                .andReturn();
        String v2Hash = objectMapper.readTree(v2Res.getResponse().getContentAsString()).path("data").path("contentHash").asText();
        assertThat(v2Hash).hasSize(64);

        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/versions/diff")
                        .param("fromVersion", "1")
                        .param("toVersion", "2")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fromVersion", is(1)))
                .andExpect(jsonPath("$.data.toVersion", is(2)))
                .andExpect(jsonPath("$.data.changes.length()", greaterThanOrEqualTo(1)));

        // F-14 住院医师提交主治审签 -> status=PENDING_SIGN, reviewStage=ATTENDING_REVIEW
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/submit-review")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-f14-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + recordVersionAfterSave + ", \"comment\": \"请主治审核\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PENDING_SIGN")))
                .andExpect(jsonPath("$.data.reviewStage", is("ATTENDING_REVIEW")));

        String signBody = """
                {
                  "versionId": "%s",
                  "attestation": "本人已完整核对病历事实与检验依据，确认签字。",
                  "reviewed": true
                }
                """.formatted(v2Id);

        // F-10 权限硬隔离：ADMIN 严禁签字 -> 403 / 50003；RESIDENT 无住院病历终签权 -> 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-f10-admin-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-f10-res-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // F-10 主治医师正常签名 -> 200 SIGNED，返回 signatureId 与匹配 contentHash
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-f10-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")))
                .andExpect(jsonPath("$.data.signatureId", notNullValue()))
                .andExpect(jsonPath("$.data.contentHash", is(v2Hash)));

        // 已签名不可原地 F-04 保存 -> 409 / 50005
        mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-f04-signed-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody.replace("\"baseVersionNo\": 1", "\"baseVersionNo\": 2")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // F-11 修订已签名病历 -> 生成新版本 v3（source=AMENDMENT），原 v2 仍保留 SIGNED
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/amend")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-f11-amend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "baseVersionNo": 2,
                                  "changeReason": "补充既往高血压病史5年",
                                  "sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "content": "反复胸痛3天加重6小时", "fields": {"durationHours": 72}},
                                    {"code": "presentIllness", "title": "现病史", "content": "患者3天前活动后出现胸骨后闷痛，既往高血压病史5年。", "fields": {}}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("DRAFT")))
                .andExpect(jsonPath("$.data.currentVersionId", not(v2Id)));

        String v2StatusInDb = jdbcTemplate.queryForObject(
                "SELECT version_status FROM emr_record_version WHERE id = ?", String.class, Long.parseLong(v2Id)
        );
        assertThat(v2StatusInDb).isEqualTo("SIGNED");

        // F-15 质控退回联动：预置 ACTIVE 归档 -> 非 QC_OFFICER 403 -> QC_OFFICER 退回后旧归档置 SUPERSEDED 且 qc_revision_notice=1
        jdbcTemplate.update(
                "UPDATE emr_record SET status = 'ARCHIVED', review_stage = 'ARCHIVED' WHERE id = ?",
                Long.parseLong(recordId)
        );
        jdbcTemplate.update(
                "INSERT INTO emr_archive (id, archive_no, record_id, version_id, archive_type, content_hash, status, archived_by, archived_at, qc_revision_notice) " +
                        "VALUES (?, ?, ?, ?, 'PDF', ?, 'ACTIVE', 3003, CURRENT_TIMESTAMP, 0)",
                998001L, "ARC-T4A-001", Long.parseLong(recordId), Long.parseLong(v2Id), v2Hash
        );
        Integer recVerBeforeQc = jdbcTemplate.queryForObject(
                "SELECT version FROM emr_record WHERE id = ?", Integer.class, Long.parseLong(recordId)
        );

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/qc-return")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-f15-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"越权退回\", \"version\": " + recVerBeforeQc + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/qc-return")
                        .header("Authorization", qcOfficer)
                        .header("Idempotency-Key", "idem-f15-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"体格检查心肺听诊记录不完整，请补全后重签\", \"version\": " + recVerBeforeQc + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStage", is("RETURNED_QC")))
                .andExpect(jsonPath("$.data.qcRevisionNotice", is(true)));

        Map<String, Object> arcRow = jdbcTemplate.queryForMap(
                "SELECT status, qc_revision_notice FROM emr_archive WHERE id = ?", 998001L
        );
        assertThat(arcRow.get("status")).isEqualTo("SUPERSEDED");
        assertThat(((Number) arcRow.get("qc_revision_notice")).intValue()).isEqualTo(1);

        // F-01 病历分页列表 & F-03 详情
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", is(1)));

        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId)
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recordId", is(recordId)));
    }
}
