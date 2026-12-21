package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T4B（F-12~F-13, K-01~K-02）9 受控 AI 工具、确认令牌 425 硬拦截、COM-12 受控归档与 OpenPDF 导出契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EmrArchiveAndExportContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private FilePort filePort;

    private String tokenFor(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private record SignedEmrContext(String encounterId, String recordId, String versionId) {
    }

    private SignedEmrContext createSignedInpatientEmr(String tag) throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String resident = tokenFor("2001", RoleCode.RESIDENT);
        String attending = tokenFor("2003", RoleCode.ATTENDING);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);

        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t4b-tpl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_T4B_%s",
                                  "recordType": "ADMISSION",
                                  "name": "归档测试入院记录模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "主诉", "required": true},
                                      {"code": "presentIllness", "title": "现病史", "required": true}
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
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4b-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "preliminaryDiagnosisCode": "I20.0",
                                  "preliminaryDiagnosisName": "不稳定型心绞痛",
                                  "admissionReason": "归档导出契约测试"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4b-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t4b-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4b-rec-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateId": "%s",
                                  "recordType": "ADMISSION",
                                  "title": "入院记录-归档测试",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data").path("recordId").asText();

        MvcResult saveRes = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4b-draft-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "baseVersionNo": 1,
                                  "changeReason": "填写归档前病历内容",
                                  "sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "content": "胸痛2天", "fields": {}},
                                    {"code": "presentIllness", "title": "现病史", "content": "患者2天前劳力后胸骨后闷痛。", "fields": {}}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode saved = objectMapper.readTree(saveRes.getResponse().getContentAsString()).path("data");
        String versionId = saved.path("currentVersionId").asText();
        long ver = saved.path("version").asLong();

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/submit-review")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-t4b-rev-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + ver + "}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-t4b-sign-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "attestation": "已核实病历内容并确认签名",
                                  "reviewed": true
                                }
                                """.formatted(versionId)))
                .andExpect(status().isOk());

        return new SignedEmrContext(encounterId, recordId, versionId);
    }

    @Test
    @DisplayName("K-01~K-02：返回冻结 9 个 AI 工具、READ 脱敏且留痕、WRITE_COMMIT 缺令牌返 425/50011 并审计 BLOCKED")
    void nineControlledToolsAndConfirmationGuard() throws Exception {
        SignedEmrContext ctx = createSignedInpatientEmr("TOOLS");
        String attending = tokenFor("2003", RoleCode.ATTENDING);

        // 1. K-01 返回 v1.4 冻结 12 个受控工具清单（原 9 个 + v1.4 新增 3 个 READ 工具）
        MvcResult toolsRes = mockMvc.perform(get("/internal/inpatient/v1/ai/tools")
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data", hasSize(12)))
                .andReturn();
        JsonNode tools = objectMapper.readTree(toolsRes.getResponse().getContentAsString()).path("data");
        Set<String> names = new HashSet<>();
        for (JsonNode t : tools) {
            names.add(t.path("name").asText());
            assertThat(t.path("inputSchema").isObject()).isTrue();
        }
        assertThat(names).containsExactlyInAnyOrder(
                "get_patient_context",
                "get_outpatient_history",
                "get_emr_history",
                "get_active_orders",
                "get_diagnostic_results",
                "get_drug_info",
                "get_emr_template",
                "search_rag_knowledge",
                "validate_emr_draft",
                "propose_emr_archive",
                "archive_emr_record",
                "get_bed_candidates"
        );

        // 2. K-02 READ 工具 get_patient_context：返回脱敏上下文且不泄露患者真实姓名“张心内”
        MvcResult readRes = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_patient_context:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-k02-read-ctx")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "encounterId": "%s",
                                  "args": {"encounterId": "%s"}
                                }
                                """.formatted(ctx.encounterId(), ctx.encounterId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")))
                .andExpect(jsonPath("$.data.toolCallId", notNullValue()))
                .andReturn();
        String readBody = readRes.getResponse().getContentAsString();
        assertThat(readBody).doesNotContain("张心内");

        // 3. K-02 WRITE_COMMIT 工具 archive_emr_record 无确认令牌 -> 硬拦截 425/50011 并审计 BLOCKED
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/archive_emr_record:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-k02-no-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "encounterId": "%s",
                                  "args": {
                                    "recordId": "%s",
                                    "versionId": "%s",
                                    "archiveType": "PDF"
                                  }
                                }
                                """.formatted(ctx.encounterId(), ctx.recordId(), ctx.versionId())))
                .andExpect(status().isTooEarly())
                .andExpect(jsonPath("$.code", is(ErrorCode.CONFIRMATION_REQUIRED.getCode())));

        Integer blockedCalls = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_tool_call WHERE encounter_id = ? AND tool_name = 'archive_emr_record' AND status = 'BLOCKED'",
                Integer.class, Long.parseLong(ctx.encounterId()));
        assertThat(blockedCalls).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("F-12~F-13：propose_emr_archive 签发令牌 → F-12 COM-12 归档 ACTIVE（fileId 授权可读 PDF，防重放）→ F-13 受控下载校验权限且禁露 storageUri")
    void archiveWithConfirmationTokenAndControlledExportDownload() throws Exception {
        SignedEmrContext ctx = createSignedInpatientEmr("ARCH");
        String attending = tokenFor("2003", RoleCode.ATTENDING);
        String resident = tokenFor("2001", RoleCode.RESIDENT);

        // 1. F-12 无效令牌拦截 -> 425/50011
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + ctx.recordId() + "/archive")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-f12-bad-tok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "confirmationId": "NON_EXISTENT_TOKEN",
                                  "archiveType": "PDF"
                                }
                                """.formatted(ctx.versionId())))
                .andExpect(status().isTooEarly())
                .andExpect(jsonPath("$.code", is(ErrorCode.CONFIRMATION_REQUIRED.getCode())));

        // 2. 通过 propose_emr_archive（WRITE_SUGGEST）获取确认令牌
        MvcResult proposeRes = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-k02-propose-arch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "encounterId": "%s",
                                  "args": {
                                    "recordId": "%s",
                                    "versionId": "%s",
                                    "archiveType": "PDF"
                                  }
                                }
                                """.formatted(ctx.encounterId(), ctx.recordId(), ctx.versionId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PENDING_CONFIRM")))
                .andExpect(jsonPath("$.data.requiresConfirmation", is(true)))
                .andExpect(jsonPath("$.data.confirmationId", notNullValue()))
                .andReturn();
        String confirmationId = objectMapper.readTree(proposeRes.getResponse().getContentAsString())
                .path("data").path("confirmationId").asText();

        // 跨用户使用令牌（resident 试图用 attending 的令牌）-> 403 或 425 拒绝
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + ctx.recordId() + "/archive")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-f12-wrong-actor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "confirmationId": "%s",
                                  "archiveType": "PDF"
                                }
                                """.formatted(ctx.versionId(), confirmationId)))
                .andExpect(status().is4xxClientError());

        // 3. F-12 归档成功 -> ACTIVE + fileId（可从 FilePort 授权读取有效 PDF）
        MvcResult archRes = mockMvc.perform(post("/api/inpatient/v1/emr-records/" + ctx.recordId() + "/archive")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-f12-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "confirmationId": "%s",
                                  "archiveType": "PDF"
                                }
                                """.formatted(ctx.versionId(), confirmationId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.status", is("ARCHIVED")))
                .andExpect(jsonPath("$.data.archiveId", notNullValue()))
                .andExpect(jsonPath("$.data.fileId", notNullValue()))
                .andExpect(jsonPath("$.data.toolCallId", notNullValue()))
                .andReturn();
        String archBody = archRes.getResponse().getContentAsString();
        assertThat(archBody).doesNotContain("storageUri");
        JsonNode archData = objectMapper.readTree(archBody).path("data");
        String archiveId = archData.path("archiveId").asText();
        String fileId = archData.path("fileId").asText();

        // 验证数据库状态与 COM-17 授权下载 PDF 内容
        String dbArchStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM emr_archive WHERE id = ?", String.class, Long.parseLong(archiveId));
        assertThat(dbArchStatus).isEqualTo("ACTIVE");

        FilePort.FileDownload downloaded = filePort.downloadFile(fileId, FilePort.BIZ_EMR_ARCHIVE, archiveId);
        assertThat(new String(downloaded.content(), 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");

        // 同一确认令牌不可二次消费（新幂等键）-> 425/50011
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + ctx.recordId() + "/archive")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-f12-replay-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "confirmationId": "%s",
                                  "archiveType": "PDF"
                                }
                                """.formatted(ctx.versionId(), confirmationId)))
                .andExpect(status().isTooEarly())
                .andExpect(jsonPath("$.code", is(ErrorCode.CONFIRMATION_REQUIRED.getCode())));

        // 4. F-13 OpenPDF 导出 + 受控下载端点（鉴权复核、禁露 storageUri）
        MvcResult exportRes = mockMvc.perform(post("/api/inpatient/v1/emr-records/" + ctx.recordId() + "/export")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-f13-pdf")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "format": "PDF",
                                  "includeEvidence": true
                                }
                                """.formatted(ctx.versionId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.format", is("PDF")))
                .andExpect(jsonPath("$.data.downloadUrl", notNullValue()))
                .andExpect(jsonPath("$.data.expiresAt", notNullValue()))
                .andReturn();
        String exportBody = exportRes.getResponse().getContentAsString();
        assertThat(exportBody).doesNotContain("storageUri");
        String downloadUrl = objectMapper.readTree(exportBody).path("data").path("downloadUrl").asText();

        // 未登录访问受控下载入口 -> 401
        mockMvc.perform(get(downloadUrl))
                .andExpect(status().isUnauthorized());

        // 授权医生下载 -> 200 且为合法 PDF 字节流
        MvcResult pdfDl = mockMvc.perform(get(downloadUrl)
                        .header("Authorization", attending))
                .andExpect(status().isOk())
                .andReturn();
        byte[] pdfBytes = pdfDl.getResponse().getContentAsByteArray();
        assertThat(pdfBytes.length).isGreaterThan(100);
        assertThat(new String(pdfBytes, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");
    }
}
