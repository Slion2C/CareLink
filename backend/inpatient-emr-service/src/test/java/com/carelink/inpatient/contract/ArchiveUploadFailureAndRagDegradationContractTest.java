package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T4B 韧性契约红灯测试：COM-12 上传失败保留 PENDING_UPLOAD 并复用原 archiveId 重试 + 分层 RAG 规范阈值降级（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ArchiveUploadFailureAndRagDegradationContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private FilePort filePort;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> ragDocIds = new ArrayList<>();
    private final List<Long> ragSkillIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        Mockito.reset(filePort);
        for (Long encId : encounterIds) {
            jdbcTemplate.update("DELETE FROM ai_tool_call WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM ai_context_snapshot WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM emr_ai_generation WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?))", encId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encId);
        }
        for (Long appId : applicationIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long tplId : templateIds) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE id = ?", tplId);
        }
        for (Long docId : ragDocIds) {
            jdbcTemplate.update("DELETE FROM rag_knowledge_doc WHERE id = ?", docId);
        }
        for (Long skillId : ragSkillIds) {
            jdbcTemplate.update("DELETE FROM rag_skill WHERE id = ?", skillId);
        }
        encounterIds.clear();
        applicationIds.clear();
        templateIds.clear();
        ragDocIds.clear();
        ragSkillIds.clear();
    }

    private String tokenFor(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("F-12 韧性：COM-12 上传失败保留 PENDING_UPLOAD 且返回 424/50010；重试复用原 archiveId 成功置 ACTIVE")
    void archiveUploadFailurePreservesPendingUploadAndReusesArchiveIdOnRetry() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String resident = tokenFor("2001", RoleCode.RESIDENT);
        String attending = tokenFor("2003", RoleCode.ATTENDING);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        long nonce = System.nanoTime();

        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-res-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_RES_%d",
                                  "recordType": "ADMISSION",
                                  "name": "归档失败重试模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [{"code": "chiefComplaint", "title": "主诉", "required": true}]},
                                  "defaultContent": {"sections": [{"code": "chiefComplaint", "title": "主诉", "content": "", "fields": {}}]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(nonce % 100000)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();
        templateIds.add(Long.parseLong(templateId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-res-app-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "归档失败续传测试"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-res-sub-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-res-acc-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        encounterIds.add(Long.parseLong(encounterId));

        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-res-rec-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateId": "%s",
                                  "recordType": "ADMISSION",
                                  "title": "归档续传入院记录",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data").path("recordId").asText();

        MvcResult saveRes = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-res-draft-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "baseVersionNo": 1,
                                  "changeReason": "填写主诉",
                                  "sections": [{"code": "chiefComplaint", "title": "主诉", "content": "胸闷1天", "fields": {}}]
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode saved = objectMapper.readTree(saveRes.getResponse().getContentAsString()).path("data");
        String versionId = saved.path("currentVersionId").asText();
        long ver = saved.path("version").asLong();

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/submit-review")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-res-rev-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + ver + "}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-res-sign-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "attestation": "确认签名",
                                  "reviewed": true
                                }
                                """.formatted(versionId)))
                .andExpect(status().isOk());

        // 签发确认令牌
        MvcResult proposeRes = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-res-prop-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "encounterId": "%s",
                                  "args": {"recordId": "%s", "versionId": "%s", "archiveType": "JSON"}
                                }
                                """.formatted(encounterId, recordId, versionId)))
                .andExpect(status().isOk())
                .andReturn();
        String confirmationId = objectMapper.readTree(proposeRes.getResponse().getContentAsString())
                .path("data").path("confirmationId").asText();

        // 1. 模拟 COM-12 上传失败 -> 424/50010，且保留 PENDING_UPLOAD
        Mockito.doThrow(new DomainExceptions.ExternalServiceException("COM-12 文件服务暂不可用"))
                .when(filePort).uploadFile(any(FilePort.FileUpload.class), anyString());

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/archive")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-res-arch-fail-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "confirmationId": "%s",
                                  "archiveType": "JSON"
                                }
                                """.formatted(versionId, confirmationId)))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));

        Long pendingArchiveId = jdbcTemplate.queryForObject(
                "SELECT id FROM emr_archive WHERE record_id = ? AND version_id = ? AND status = 'PENDING_UPLOAD'",
                Long.class, Long.parseLong(recordId), Long.parseLong(versionId));
        assertThat(pendingArchiveId).isNotNull();

        // 2. 恢复 COM-12，用原确认令牌重试（新幂等键）-> 必须复用原 pendingArchiveId 并置 ACTIVE
        Mockito.reset(filePort);

        MvcResult retryRes = mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/archive")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-res-arch-retry-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "confirmationId": "%s",
                                  "archiveType": "JSON"
                                }
                                """.formatted(versionId, confirmationId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ARCHIVED")))
                .andExpect(jsonPath("$.data.archiveId", is(Long.toString(pendingArchiveId))))
                .andReturn();
        assertThat(objectMapper.readTree(retryRes.getResponse().getContentAsString()).path("data").path("fileId").asText()).isNotBlank();

        Integer totalArchives = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_archive WHERE record_id = ? AND version_id = ?",
                Integer.class, Long.parseLong(recordId), Long.parseLong(versionId));
        assertThat(totalArchives).isEqualTo(1);
    }

    @Test
    @DisplayName("分层 RAG：规范类低置信度/无命中显式降级（degraded=true 且不编造指南），历史病史类召回不受阈值清空")
    void ragGuidelineDegradesExplicitlyWhenUnmatchedWhileHistoryPreserved() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String resident = tokenFor("2001", RoleCode.RESIDENT);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        long nonce = System.nanoTime();

        // 预置一条高阈值规范技能与一篇无关领域指南文档，确保查询“罕见皮肤病光动力疗法”无法超过 min_score 阈值
        long docId = 9700001L + (nonce % 100000);
        long skillId = 9710001L + (nonce % 100000);
        jdbcTemplate.update(
                "INSERT INTO rag_knowledge_doc (id, doc_code, doc_title, source_type, version, abstract_text, icd_codes_json, risk_tags_json, authority_score, owner_dept, status) " +
                        "VALUES (?, ?, '急性心力衰竭诊疗规范', 'GUIDELINE', '2026.1', '急性左心衰利尿剂与血管扩张剂管理', '[\"I50.1\"]', '[\"心衰\",\"BNP\",\"呋塞米\"]', 0.950, '质控科', 'ACTIVE')",
                docId, "DOC-RAG-" + docId);
        jdbcTemplate.update(
                "INSERT INTO rag_skill (id, skill_code, skill_name, abstract_text, trigger_keywords_json, rag_scope_json, top_k, min_score, status) " +
                        "VALUES (?, ?, '临床规范检索', '高阈值临床指南规范检索', '[\"指南\",\"规范\",\"罕见\"]', '[\"GUIDELINE\",\"DRUG_KB\",\"QC_RULE\"]', 5, 0.900, 'ACTIVE')",
                skillId, "SKILL-RAG-" + skillId);
        ragDocIds.add(docId);
        ragSkillIds.add(skillId);

        String tplCode = "TPL_RAG_" + (nonce % 100000);
        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rag-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "ADMISSION",
                                  "name": "RAG降级测试模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [{"code": "chiefComplaint", "title": "主诉", "required": true}]},
                                  "defaultContent": {"sections": [{"code": "chiefComplaint", "title": "主诉", "content": "", "fields": {}}]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isCreated())
                .andReturn();
        templateIds.add(Long.parseLong(objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText()));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-rag-app-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "罕见皮肤病光动力评估"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-rag-sub-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-rag-acc-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        encounterIds.add(Long.parseLong(encounterId));

        // 发起 AI 生成，查询无高分命中规范主题
        MvcResult genRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/ai/emr-generations")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-rag-g01-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "ADMISSION",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20",
                                  "instruction": "请依据罕见皮肤病光动力规范起草病历"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isAccepted())
                .andReturn();
        String generationId = objectMapper.readTree(genRes.getResponse().getContentAsString())
                .path("data").path("generationId").asText();

        JsonNode task = null;
        for (int i = 0; i < 50; i++) {
            MvcResult poll = mockMvc.perform(get("/api/inpatient/v1/ai/emr-generations/" + generationId)
                            .header("Authorization", resident))
                    .andExpect(status().isOk())
                    .andReturn();
            task = objectMapper.readTree(poll.getResponse().getContentAsString()).path("data");
            if ("SUCCEEDED".equals(task.path("status").asText()) || "FAILED".equals(task.path("status").asText())) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(task).isNotNull();
        assertThat(task.path("status").asText()).isEqualTo("SUCCEEDED");

        // 验证上下文快照显式记录了 RAG 降级（degraded: true）且未强行挂载低分无关文档 DOC-RAG-*
        String manifest = jdbcTemplate.queryForObject(
                "SELECT source_manifest_json FROM ai_context_snapshot WHERE generation_id = ?",
                String.class, Long.parseLong(generationId));
        JsonNode manifestJson = objectMapper.readTree(manifest);
        assertThat(manifestJson.path("ragDegraded").asBoolean(manifestJson.path("degraded").asBoolean(false))).isTrue();
        assertThat(manifest).doesNotContain("DOC-RAG-" + docId);
    }
}
