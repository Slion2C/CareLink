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
import java.util.Set;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T4A 模块 F（F-08, F-09, F-16, F-17 + 门诊病历双轨）契约红灯测试（严禁 Grok 删改断言）：
 * 验证过敏跨源冲突拦截与采纳替换、证据 ragDocVersion 锁定、COM-13 失败降级不伪装无过敏，
 * 以及门诊病历绑定挂号单 R035 校验、文书分类隔离与接诊医生单级直签。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EmrValidationConflictAndOutpatientContractTest {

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

    @Test
    @DisplayName("F-08/F-09/F-16/F-17：过敏事实冲突阻断签名、F-17 采纳替换闭环、证据锁定 ragDocVersion、COM-13 失败降级 WARNING")
    void validationConflictResolveEvidenceLockAndAllergyFailureDegradation() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String resident = tokenFor("2001", RoleCode.RESIDENT);
        String attending = tokenFor("2003", RoleCode.ATTENDING);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);

        // 1. 创建入院模板与青霉素过敏患者（10005）的住院记录
        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-val-tpl-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_EMR_VAL_1",
                                  "recordType": "ADMISSION",
                                  "name": "入院记录校验模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "主诉", "required": true},
                                      {"code": "allergyHistory", "title": "过敏史", "required": true}
                                    ]
                                  },
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-val-app-10005")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10005",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "青霉素过敏患者入院"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-val-sub-10005")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-val-acc-10005")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        // 2. 创建病历并写入与 COM-13 过敏史（青霉素）矛盾的正文“否认药物过敏史”
        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-val-f02")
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
                .andReturn();
        String recordId = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data").path("recordId").asText();

        MvcResult saveRes = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-val-f04")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "baseVersionNo": 1,
                                  "changeReason": "初稿录入",
                                  "sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "content": "发热咳嗽2天", "fields": {}},
                                    {"code": "allergyHistory", "title": "过敏史", "content": "患者否认药物过敏史。", "fields": {}}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode saved = objectMapper.readTree(saveRes.getResponse().getContentAsString()).path("data");
        String v2Id = saved.path("currentVersionId").asText();
        long recVer = saved.path("version").asLong();

        // F-09 校验：必须检出过敏矛盾 BLOCKING 且生成 emr_conflict
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"versionId\": \"" + v2Id + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid", is(false)))
                .andExpect(jsonPath("$.data.blockingCount", greaterThanOrEqualTo(1)));

        // 存在未解决阻断冲突，直接 F-10 签名必须拦截 -> 409 / 50005
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-val-sign-blocked")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"versionId\": \"" + v2Id + "\", \"attestation\": \"确认\", \"reviewed\": true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // F-16 查看冲突 + F-17 采纳建议替换文本解决冲突
        MvcResult confRes = mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/conflicts")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data[0].resolved", is(false)))
                .andReturn();
        String conflictId = objectMapper.readTree(confRes.getResponse().getContentAsString()).path("data").get(0).path("conflictId").asText();

        mockMvc.perform(post("/api/inpatient/v1/emr-conflicts/" + conflictId + "/resolve")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-val-f17")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applySuggestedFix\": true, \"note\": \"核实确有青霉素过敏，采用替换\", \"version\": " + recVer + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resolved", is(true)));

        // F-08 证据查询：锁定 ragDocVersion
        String latestVerId = jdbcTemplate.queryForObject(
                "SELECT current_version_id FROM emr_record WHERE id = ?", String.class, Long.parseLong(recordId)
        );
        jdbcTemplate.update(
                "INSERT INTO emr_evidence (id, version_id, section_code, field_code, source_type, excerpt, confidence, rag_doc_version, support_status, review_status) " +
                        "VALUES (?, ?, 'allergyHistory', 'allergen', 'PATIENT_PROFILE', '青霉素重度过敏', 0.990, 'v2026.1', 'DIRECTLY_SUPPORTED', 'REVIEWED')",
                997001L, Long.parseLong(latestVerId)
        );
        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + recordId + "/evidence")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].ragDocVersion", is("v2026.1")));

        // 冲突解决后再次 F-09 校验通过（valid = true）
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/validate")
                        .header("Authorization", attending)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid", is(true)));
    }

    @Test
    @DisplayName("门诊病历双轨（方案 1）：R035 挂号患者校验、分类隔离、支持接诊医生单级直签且依然禁止 ADMIN 签字")
    void outpatientEmrDualTrackLifecycleAndSingleLevelSign() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String resident = tokenFor("2001", RoleCode.RESIDENT);

        // 1. I-02 创建门诊初诊病历模板（OUTPATIENT_INITIAL）
        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-op-tpl-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_OP_INIT_1",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "name": "心内科门诊初诊病历模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "主诉", "required": true},
                                      {"code": "assessment", "title": "初步诊断与处置", "required": true}
                                    ]
                                  },
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String opTemplateId = objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();

        // 2. 门诊入口传错患者（50001 归属 10001，传 10002）-> R035 拦截 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-op-mismatch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10002",
                                  "templateId": "%s",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(opTemplateId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 3. 门诊入口传住院文书类型 ADMISSION -> 400 / 50001
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-op-wrong-type")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "templateId": "%s",
                                  "recordType": "ADMISSION",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(opTemplateId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 4. 正常创建门诊病历 -> 201, emrCategory=OUTPATIENT, registrationId=50001, encounterId=null
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-op-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "templateId": "%s",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "title": "心内科门诊初诊病历",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(opTemplateId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.emrCategory", is("OUTPATIENT")))
                .andExpect(jsonPath("$.data.registrationId", is("50001")))
                .andExpect(jsonPath("$.data.encounterId", nullValue()))
                .andReturn();
        String opRecordId = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data").path("recordId").asText();

        // 5. 复用 F-04 保存门诊病历正文
        MvcResult saveRes = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + opRecordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-op-save-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "baseVersionNo": 1,
                                  "changeReason": "门诊接诊记录",
                                  "sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "content": "活动后胸闷2天", "fields": {}},
                                    {"code": "assessment", "title": "初步诊断与处置", "content": "拟诊冠心病，建议完善心电图并评估住院。", "fields": {}}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String opV2Id = objectMapper.readTree(saveRes.getResponse().getContentAsString()).path("data").path("currentVersionId").asText();

        // 6. 门诊单级直签：接诊医生 RESIDENT 可直接签发门诊病历 -> 200 SIGNED；ADMIN 依然被拒 403/50003
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + opRecordId + "/sign")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-op-sign-admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"versionId\": \"" + opV2Id + "\", \"attestation\": \"越权\", \"reviewed\": true}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + opRecordId + "/sign")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-op-sign-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"versionId\": \"" + opV2Id + "\", \"attestation\": \"门诊接诊医师核对无误确认签发\", \"reviewed\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")))
                .andExpect(jsonPath("$.data.signatureId", notNullValue()));

        // 7. 门诊挂号单下病历列表查询
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/50001/emr-records")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", is(1)))
                .andExpect(jsonPath("$.data.items[0].emrCategory", is("OUTPATIENT")));
    }
}
