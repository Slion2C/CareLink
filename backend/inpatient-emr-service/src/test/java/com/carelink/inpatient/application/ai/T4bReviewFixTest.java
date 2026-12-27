package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.ai.AiModels.AiRecommendation;
import com.carelink.inpatient.application.ai.AiModels.ConfirmIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.GenerateEmrRequest;
import com.carelink.inpatient.application.ai.AiModels.ParseIntentRequest;
import com.carelink.inpatient.application.ai.AiModels.ReasonRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.VersionedActionRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.emr.EmrExportStore;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubAiPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubFilePort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPharmacyPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiToolCallMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrEvidenceMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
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
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * review-t4b-01 回归：归档范围、确认令牌、脱敏、冻结 DTO、审计与并发。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class T4bReviewFixTest {

    private static final String PHONE = "13812345678";
    private static final String ID_CARD = "110101199001011234";
    private static final String NAME = "张心内";

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EmrArchiveService archives;
    @Autowired private EmrRecordRepository emrRecordRepository;
    @Autowired private EmrRecordVersionMapper versionMapper;
    @Autowired private EmrSignatureMapper signatureMapper;
    @Autowired private EmrArchiveMapper archiveMapper;
    @Autowired private EmrEvidenceMapper evidenceMapper;
    @Autowired private AiToolCallMapper toolCallMapper;
    @Autowired private InpatientEncounterRepository encounterRepository;
    @Autowired private WardRepository wardRepository;
    @SpyBean private StubFilePort filePort;
    @Autowired private StaffPort staffPort;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private EmrExportStore exportStore;
    @Autowired private SqlSession sqlSession;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private Clock clock;
    @SpyBean private StubAiPort aiPort;
    @SpyBean private StubPatientPort patientPort;
    @SpyBean private StubPharmacyPort pharmacyPort;

    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> outpatientRecordIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        reset(aiPort, patientPort, pharmacyPort, filePort);
        SecurityContextHolder.clearContext();
        for (Long recordId : outpatientRecordIds) {
            jdbcTemplate.update("DELETE FROM ai_tool_call WHERE encounter_id = 0 AND CAST(request_args_json AS VARCHAR) LIKE ?", "%" + recordId + "%");
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id = ?)", recordId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", recordId);
        }
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM ai_tool_call WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_context_snapshot WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM emr_ai_generation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM doctor_intent WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM order_execution_plan WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encounterId);
            jdbcTemplate.update("DELETE FROM order_item WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encounterId);
            jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encounterId);
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?))", encounterId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encounterId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long applicationId : applicationIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", applicationId);
        }
        for (Long templateId : templateIds) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE id = ?", templateId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long roomTypeId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", roomTypeId);
        }
    }

    @Test
    @DisplayName("草稿导出返回 409/50005")
    void draftExportIsRejected() throws Exception {
        long nonce = System.nanoTime();
        Chart chart = draftInpatient(nonce);
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + chart.recordId + "/export")
                        .header("Authorization", token("2003", RoleCode.ATTENDING))
                        .header("Idempotency-Key", key("draft-exp", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","format":"PDF","includeEvidence":false}
                                """.formatted(chart.versionId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("空哈希与被篡改的签名哈希不能导出")
    void blankOrTamperedHashIsRejected() throws Exception {
        long nonce = System.nanoTime();
        Chart chart = signedInpatient(nonce);
        jdbcTemplate.update("UPDATE emr_record_version SET content_hash = '' WHERE id = ?", Long.parseLong(chart.versionId));
        exportExpectConflict(chart, key("blank-hash", nonce));

        String other = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        jdbcTemplate.update("UPDATE emr_record_version SET content_hash = ? WHERE id = ?", other, Long.parseLong(chart.versionId));
        exportExpectConflict(chart, key("bad-hash", nonce));
    }

    @Test
    @DisplayName("门诊归档走哨兵住院号，越权导出和下载被拒绝，顶层确认令牌可以归档")
    void outpatientArchiveExportAndScope() throws Exception {
        long nonce = System.nanoTime();
        Chart chart = signedOutpatient(nonce);
        String author = token("2001", RoleCode.RESIDENT);
        String otherDoctor = token("2002", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + chart.recordId + "/export")
                        .header("Authorization", otherDoctor)
                        .header("Idempotency-Key", key("op-xdoc", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(exportBody(chart.versionId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + chart.recordId + "/export")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key("op-nurse", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(exportBody(chart.versionId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        MvcResult propose = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", author)
                        .header("Idempotency-Key", key("op-propose", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"args":{"recordId":"%s","versionId":"%s","archiveType":"JSON"}}
                                """.formatted(chart.recordId, chart.versionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PENDING_CONFIRM")))
                .andReturn();
        String confirmationId = objectMapper.readTree(propose.getResponse().getContentAsString())
                .path("data").path("confirmationId").asText();
        Long auditEncounter = jdbcTemplate.queryForObject(
                "SELECT encounter_id FROM ai_tool_call WHERE confirmation_id = ?",
                Long.class, com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(confirmationId));
        String args = jdbcTemplate.queryForObject(
                "SELECT CAST(request_args_json AS VARCHAR) FROM ai_tool_call WHERE confirmation_id = ?",
                String.class, com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(confirmationId));
        assertThat(auditEncounter).isZero();
        assertThat(args).contains("OUTPATIENT").contains("50001");

        MvcResult archived = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/archive_emr_record:execute")
                        .header("Authorization", author)
                        .header("Idempotency-Key", key("op-commit", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"args":{"recordId":"%s","versionId":"%s","archiveType":"JSON"},"confirmationId":"%s"}
                                """.formatted(chart.recordId, chart.versionId, confirmationId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")))
                .andExpect(jsonPath("$.data.result.status", is("ARCHIVED")))
                .andExpect(jsonPath("$.data.result.fileId", notNullValue()))
                .andExpect(jsonPath("$.data.result.qcRevisionNotice", is(false)))
                .andReturn();
        String body = archived.getResponse().getContentAsString();
        assertThat(body).doesNotContain("storageUri");
        assertThat(text(
                "SELECT status FROM ai_tool_call WHERE confirmation_id = ? AND tool_name = 'propose_emr_archive'",
                com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(confirmationId)
        )).isEqualTo("SUPERSEDED");

        MvcResult exported = mockMvc.perform(post("/api/inpatient/v1/emr-records/" + chart.recordId + "/export")
                        .header("Authorization", author)
                        .header("Idempotency-Key", key("op-exp", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(exportBody(chart.versionId)))
                .andExpect(status().isOk())
                .andReturn();
        String downloadUrl = objectMapper.readTree(exported.getResponse().getContentAsString())
                .path("data").path("downloadUrl").asText();
        mockMvc.perform(get(downloadUrl).header("Authorization", otherDoctor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get(downloadUrl).header("Authorization", nurse))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get(downloadUrl).header("Authorization", author))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("缺参、多余字段和上传失败都会留下脱敏失败审计")
    void schemaAndUploadFailuresAreAudited() throws Exception {
        long nonce = System.nanoTime();
        String attending = token("2003", RoleCode.ATTENDING);
        int beforeMissing = failedCount("get_patient_context");
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_patient_context:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", key("schema-miss", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        assertThat(failedCount("get_patient_context")).isGreaterThan(beforeMissing);
        assertThat(latestFailedEncounter("get_patient_context")).isZero();

        Chart chart = signedInpatient(nonce);
        int beforeExtra = failedCount("get_patient_context");
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_patient_context:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", key("schema-extra", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"encounterId":"%s","args":{"encounterId":"%s","leak":"%s %s"}}
                                """.formatted(chart.encounterId, chart.encounterId, NAME, PHONE)))
                .andExpect(status().isBadRequest());
        assertThat(failedCount("get_patient_context")).isGreaterThan(beforeExtra);
        String failedArgs = jdbcTemplate.queryForObject(
                "SELECT CAST(request_args_json AS VARCHAR) FROM ai_tool_call WHERE tool_name = 'get_patient_context' AND status = 'FAILED' ORDER BY id DESC LIMIT 1",
                String.class);
        assertThat(failedArgs).doesNotContain(NAME).doesNotContain(PHONE);
        runAs("2003", RoleCode.ATTENDING, () -> {
            var proposal = archives.propose(chart.encounterId, chart.recordId, chart.versionId, "JSON");
            EmrArchiveService failing = service(throwingUpload(filePort));
            assertThatThrownBy(() -> failing.archive(
                    chart.recordId,
                    key("upload-fail", nonce),
                    new ArchiveEmrRequest(chart.versionId, proposal.confirmationId(), "JSON")
            )).isInstanceOf(DomainExceptions.ExternalServiceException.class);
            assertThat(text("SELECT status FROM emr_archive WHERE record_id = ?", Long.parseLong(chart.recordId))).isEqualTo("PENDING_UPLOAD");
            assertThat(text("SELECT status FROM ai_tool_call WHERE confirmation_id = ?", com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(proposal.confirmationId()))).isEqualTo("PENDING_CONFIRM");
            Integer failed = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM ai_tool_call WHERE encounter_id = ? AND tool_name = 'archive_emr_record' AND status = 'FAILED'",
                    Integer.class, Long.parseLong(chart.encounterId));
            assertThat(failed).isGreaterThanOrEqualTo(1);
            ArchiveResult retried = archives.archive(
                    chart.recordId,
                    key("upload-retry", nonce),
                    new ArchiveEmrRequest(chart.versionId, proposal.confirmationId(), " ")
            );
            assertThat(retried.status()).isEqualTo("ARCHIVED");
            assertThat(retried.qcRevisionNotice()).isFalse();
            assertThat(retried.fileId()).matches("\\d+");
        });
    }

    @Test
    @DisplayName("同一确认令牌并发归档只有一方成功，另一方返回 425 并记 BLOCKED")
    void concurrentArchiveConsumesTokenOnce() throws Exception {
        long nonce = System.nanoTime();
        Chart chart = signedInpatient(nonce);
        String attending = token("2003", RoleCode.ATTENDING);
        MvcResult propose = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", key("race-propose", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"encounterId":"%s","args":{"recordId":"%s","versionId":"%s","archiveType":"JSON"}}
                                """.formatted(chart.encounterId, chart.recordId, chart.versionId)))
                .andExpect(status().isOk())
                .andReturn();
        String confirmationId = objectMapper.readTree(propose.getResponse().getContentAsString())
                .path("data").path("confirmationId").asText();
        String payload = """
                {"versionId":"%s","confirmationId":"%s"}
                """.formatted(chart.versionId, confirmationId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<MvcResult> results = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                String idem = key("race-" + i, nonce);
                pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    MvcResult result = mockMvc.perform(post("/api/inpatient/v1/emr-records/" + chart.recordId + "/archive")
                                    .header("Authorization", attending)
                                    .header("Idempotency-Key", idem)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(payload))
                            .andReturn();
                    synchronized (results) {
                        results.add(result);
                    }
                    return null;
                });
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(results).hasSize(2);
        List<Integer> statuses = results.stream().map(result -> result.getResponse().getStatus()).sorted().toList();
        assertThat(statuses).containsExactly(200, 425);
        String blockedBody = results.stream()
                .filter(result -> result.getResponse().getStatus() == 425)
                .findFirst().orElseThrow()
                .getResponse().getContentAsString();
        assertThat(objectMapper.readTree(blockedBody).path("code").asInt()).isEqualTo(ErrorCode.CONFIRMATION_REQUIRED.getCode());
        assertThat(text("SELECT status FROM emr_record WHERE id = ?", Long.parseLong(chart.recordId))).isEqualTo("ARCHIVED");
        assertThat(count("SELECT COUNT(*) FROM emr_archive WHERE record_id = ? AND status = 'ACTIVE'", Long.parseLong(chart.recordId))).isEqualTo(1);
        assertThat(text(
                "SELECT status FROM ai_tool_call WHERE confirmation_id = ? AND tool_name = 'propose_emr_archive'",
                com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(confirmationId)
        )).isEqualTo("SUPERSEDED");
        assertThat(count(
                "SELECT COUNT(*) FROM ai_tool_call WHERE encounter_id = ? AND tool_name = 'archive_emr_record' AND status = 'BLOCKED'",
                Long.parseLong(chart.encounterId)
        )).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("意图、生成和预审不泄露明文，冻结 DTO 可映射，重复动作只执行一次")
    void piiMappingGenerationAndPreReview() throws Exception {
        ArchiveResult archive = objectMapper.readValue("""
                {"archiveId":"1","archiveNo":"AR1","recordId":"2","versionId":"3","contentHash":"ab","archiveType":"JSON","status":"ARCHIVED","fileId":"700001","toolCallId":"9","archivedAt":"2026-12-20T00:00:00Z","supersededByArchiveId":null,"qcRevisionNotice":true}
                """, ArchiveResult.class);
        assertThat(archive.qcRevisionNotice()).isTrue();
        assertThat(objectMapper.readTree(objectMapper.writeValueAsString(archive)).path("qcRevisionNotice").isBoolean()).isTrue();
        ArchiveEmrRequest optionalType = objectMapper.readValue(
                "{\"versionId\":\"3\",\"confirmationId\":\"tok\"}", ArchiveEmrRequest.class);
        assertThat(optionalType.archiveType()).isNull();
        GenerateEmrRequest generated = objectMapper.readValue("""
                {"recordType":"ADMISSION","templateCode":"T","recordDate":"2026-12-20","instruction":"写","additionalSourceIds":["a","b"]}
                """, GenerateEmrRequest.class);
        assertThat(generated.additionalSourceIds()).containsExactly("a", "b");
        ParseIntentRequest parsed = objectMapper.readValue(
                "{\"utterance\":\"开立\",\"contextRecordId\":\"99\"}", ParseIntentRequest.class);
        assertThat(parsed.contextRecordId()).isEqualTo("99");
        ConfirmIntentRequest confirm = objectMapper.readValue(
                "{\"selectedActionIds\":[\"1\"],\"overrides\":{\"1\":{\"itemName\":\"复核氯化钠\"}}}", ConfirmIntentRequest.class);
        assertThat(confirm.overrides().path("1").path("itemName").asText()).isEqualTo("复核氯化钠");
        VersionedActionRequest cancel = objectMapper.readValue(
                "{\"version\":0,\"comment\":\"改为手工书写\"}", VersionedActionRequest.class);
        assertThat(cancel.comment()).isEqualTo("改为手工书写");
        ReasonRequest reason = objectMapper.readValue(
                "{\"reason\":\"暂不\",\"version\":0,\"expectedStatus\":\"PARSED\"}", ReasonRequest.class);
        assertThat(reason.expectedStatus()).isEqualTo("PARSED");
        ToolExecuteRequest tool = objectMapper.readValue(
                "{\"args\":{\"recordId\":\"2\"},\"confirmationId\":\"tok\"}", ToolExecuteRequest.class);
        assertThat(tool.confirmationId()).isEqualTo("tok");
        AiRecommendation recommendation = objectMapper.readValue("""
                {"recommendationId":"1","encounterId":"2","applicationId":null,"orderId":"3","recommendationType":"ORDER_PRE_REVIEW","status":"OPEN","engine":"HYBRID","modelName":"stub","promptVersion":"1","inputSummary":{},"candidates":[],"recommended":{},"explanation":"青霉素","confidence":0.900,"expiresAt":null,"acceptedBy":null,"acceptedAt":null,"acceptedResultId":null}
                """, AiRecommendation.class);
        assertThat(recommendation.engine()).isEqualTo("HYBRID");
        assertThat(recommendation.confidence()).isEqualByComparingTo(new BigDecimal("0.900"));

        Admitted home = admit("10001", "PII");
        String resident = token("2001", RoleCode.RESIDENT, Set.of(home.wardId));
        clearInvocations(aiPort);
        String utterance = "请为" + NAME + "开立临时医嘱氯化钠，电话" + PHONE + "，证件" + ID_CARD;
        MvcResult intentRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + home.encounterId + "/ai/intents")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("intent", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ParseIntentRequest(utterance, NAME + "-ctx"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PARSED")))
                .andReturn();
        String intentBody = intentRes.getResponse().getContentAsString();
        assertNoSecrets(intentBody);
        JsonNode intent = objectMapper.readTree(intentBody).path("data");
        String intentId = intent.path("intentId").asText();
        String storedUtterance = text("SELECT utterance FROM doctor_intent WHERE id = ?", Long.parseLong(intentId));
        assertNoSecrets(storedUtterance);
        String actionId = null;
        for (JsonNode action : intent.path("actions")) {
            if ("CREATE_ORDER_DRAFT".equals(action.path("type").asText())) {
                actionId = action.path("actionId").asText();
            }
        }
        assertThat(actionId).isNotBlank();
        mockMvc.perform(post("/api/inpatient/v1/ai/intents/" + intentId + "/confirm")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("confirm", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"selectedActionIds":["%s","%s"],"overrides":{"%s":{"itemName":"复核氯化钠"}}}
                                """.formatted(actionId, actionId, actionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("EXECUTED")));
        assertThat(count(
                "SELECT COUNT(*) FROM inpatient_order WHERE encounter_id = ? AND related_intent_id = ?",
                Long.parseLong(home.encounterId), Long.parseLong(intentId)
        )).isEqualTo(1);
        assertThat(text(
                "SELECT item_name FROM order_item WHERE order_id IN (SELECT id FROM inpatient_order WHERE related_intent_id = ?)",
                Long.parseLong(intentId)
        )).isEqualTo("复核氯化钠");

        MvcResult rejectParse = mockMvc.perform(post("/api/inpatient/v1/encounters/" + home.encounterId + "/ai/intents")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("reject-parse", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"utterance\":\"准备办理出院\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String rejectId = objectMapper.readTree(rejectParse.getResponse().getContentAsString()).path("data").path("intentId").asText();
        mockMvc.perform(post("/api/inpatient/v1/ai/intents/" + rejectId + "/reject")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("reject-bad", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"状态不符\",\"version\":0,\"expectedStatus\":\"EXECUTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/ai/intents/" + rejectId + "/reject")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("reject-ok", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"暂不执行\",\"version\":0,\"expectedStatus\":\"PARSED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("REJECTED")));

        String templateCode = "GROK_T4BF_AI_" + (System.nanoTime() % 100000);
        createAdmissionTemplate(templateCode);
        String instruction = "请结合" + NAME + "的电话" + PHONE + "和证件" + ID_CARD + "起草入院记录";
        MvcResult generation = mockMvc.perform(post("/api/inpatient/v1/encounters/" + home.encounterId + "/ai/emr-generations")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("gen", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"recordType":"ADMISSION","templateCode":"%s","recordDate":"2026-12-20","instruction":"%s","additionalSourceIds":["%s-src"]}
                                """.formatted(templateCode, instruction, NAME)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code", is(200)))
                .andReturn();
        String generationId = objectMapper.readTree(generation.getResponse().getContentAsString()).path("data").path("generationId").asText();
        assertNoSecrets(text("SELECT instruction FROM emr_ai_generation WHERE id = ?", Long.parseLong(generationId)));
        JsonNode task = null;
        for (int i = 0; i < 50; i++) {
            MvcResult poll = mockMvc.perform(get("/api/inpatient/v1/ai/emr-generations/" + generationId)
                            .header("Authorization", resident))
                    .andExpect(status().isOk())
                    .andReturn();
            task = objectMapper.readTree(poll.getResponse().getContentAsString()).path("data");
            String state = task.path("status").asText();
            if ("SUCCEEDED".equals(state) || "FAILED".equals(state)) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(task.path("status").asText()).isEqualTo("SUCCEEDED");
        String manifest = jdbcTemplate.queryForObject(
                "SELECT CAST(source_manifest_json AS VARCHAR) FROM ai_context_snapshot WHERE generation_id = ?",
                String.class, Long.parseLong(generationId));
        assertNoSecrets(manifest);
        assertThat(manifest).contains("\"labs\"").contains("\"exams\"").contains("additionalSourceIds").contains("warning");
        ArgumentCaptor<AiPort.AiStructuredRequest> captured = ArgumentCaptor.forClass(AiPort.AiStructuredRequest.class);
        verify(aiPort, atLeastOnce()).structured(captured.capture());
        assertThat(captured.getAllValues()).anyMatch(request -> request.sceneCode() == AiPort.InpatientAiScene.DOCTOR_INTENT);
        assertThat(captured.getAllValues()).anyMatch(request -> request.sceneCode() == AiPort.InpatientAiScene.EMR_GENERATION
                && request.input().toString().contains("additionalSourceIds"));
        for (AiPort.AiStructuredRequest request : captured.getAllValues()) {
            assertNoSecrets(request.input().toString());
        }

        long cancelId = 880000000000L + (System.nanoTime() % 1000000);
        jdbcTemplate.update(
                "INSERT INTO emr_ai_generation (id, generation_no, encounter_id, template_id, record_type, requested_by, status, progress_stage, progress_percent, version) VALUES (?, ?, ?, ?, 'ADMISSION', 3001, 'QUEUED', 'CONTEXT', 10, 0)",
                cancelId, "GEN-T4BF-" + cancelId, Long.parseLong(home.encounterId), templateIds.get(templateIds.size() - 1));
        mockMvc.perform(post("/api/inpatient/v1/ai/emr-generations/" + cancelId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("cancel", cancelId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"comment\":\"改为手工书写\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));
        assertThat(text("SELECT error_message FROM emr_ai_generation WHERE id = ?", cancelId)).isEqualTo("改为手工书写");

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/validate_emr_draft:execute")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("validate", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"encounterId":"%s","args":{"recordId":"%s"}}
                                """.formatted(home.encounterId, task.path("recordId").asText())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")))
                .andExpect(jsonPath("$.data.result.blocking").isArray());

        Admitted allergy = admit("10005", "REV");
        String reviewer = token("2001", RoleCode.RESIDENT, Set.of(allergy.wardId));
        long orderId = System.nanoTime();
        long itemId = orderId + 1;
        long planId = orderId + 2;
        jdbcTemplate.update(
                "INSERT INTO inpatient_order (id, order_no, encounter_id, doctor_id, order_type, status, source, version) VALUES (?, ?, ?, 3001, 'STAT', 'ACTIVE', 'MANUAL', 0)",
                orderId, "T4BF" + (orderId % 1000000000L), Long.parseLong(allergy.encounterId));
        jdbcTemplate.update(
                "INSERT INTO order_item (id, order_id, item_type, item_code, item_name, quantity, version) VALUES (?, ?, 'DRUG', 'DRUG-PEN-01', '注射用青霉素钠', 1, 0)",
                itemId, orderId);
        jdbcTemplate.update(
                "INSERT INTO order_execution_plan (id, order_id, order_item_id, plan_date, planned_time, sequence_no, status, version) VALUES (?, ?, ?, '2026-12-20', '2026-12-20 02:00:00', 1, 'PENDING', 0)",
                planId, orderId, itemId);
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_active_orders:execute")
                        .header("Authorization", reviewer)
                        .header("Idempotency-Key", key("orders", orderId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"encounterId":"%s","args":{"encounterId":"%s"}}
                                """.formatted(allergy.encounterId, allergy.encounterId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result.orders[0].executionPlans.total", is(1)))
                .andExpect(jsonPath("$.data.result.orders[0].executionPlans.byStatus.PENDING", is(1)));

        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + allergy.encounterId + "/orders")
                        .header("Authorization", reviewer)
                        .header("Idempotency-Key", key("pen", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"orderType":"STAT","startTime":"2026-12-20T02:00:00Z","source":"MANUAL","dryRun":false,"items":[{"itemType":"DRUG","itemCode":"DRUG-PEN-01","itemName":"注射用青霉素钠","quantity":1.000,"unit":"支","unitPrice":15.00,"dosage":"80万U","frequencyCode":"STAT","routeCode":"IVGTT","highRisk":true,"skinTestRequired":true}]}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String draftOrderId = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("orderId").asText();
        MvcResult review = mockMvc.perform(post("/api/inpatient/v1/encounters/" + allergy.encounterId + "/ai/order-pre-reviews")
                        .header("Authorization", reviewer)
                        .header("Idempotency-Key", key("preview", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + draftOrderId + "\",\"focus\":\"过敏\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recommendationType", is("ORDER_PRE_REVIEW")))
                .andExpect(jsonPath("$.data.engine", is("RULE")))
                .andExpect(jsonPath("$.data.orderId", is(draftOrderId)))
                .andReturn();
        assertThat(review.getResponse().getContentAsString()).contains("青霉素");
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", Long.parseLong(draftOrderId))).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("住院提案省略 encounterId 时从病历推导，不一致则拒绝")
    void inpatientProposeDerivesEncounterId() throws Exception {
        long nonce = System.nanoTime();
        Chart chart = signedInpatient(nonce);
        String attending = token("2003", RoleCode.ATTENDING);
        MvcResult propose = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", key("derive", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"args":{"recordId":"%s","versionId":"%s","archiveType":"JSON"}}
                                """.formatted(chart.recordId, chart.versionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PENDING_CONFIRM")))
                .andExpect(jsonPath("$.data.confirmationId", notNullValue()))
                .andReturn();
        String confirmationId = objectMapper.readTree(propose.getResponse().getContentAsString())
                .path("data").path("confirmationId").asText();
        Long storedEncounter = jdbcTemplate.queryForObject(
                "SELECT encounter_id FROM ai_tool_call WHERE confirmation_id = ? AND tool_name = 'propose_emr_archive'",
                Long.class,
                com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(confirmationId));
        assertThat(storedEncounter).isEqualTo(Long.parseLong(chart.encounterId));

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", key("mismatch", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"encounterId":"1","args":{"recordId":"%s","versionId":"%s","archiveType":"JSON","encounterId":"1"}}
                                """.formatted(chart.recordId, chart.versionId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
    }

    @Test
    @DisplayName("门诊草稿校验拒绝跨医生和护士，作者与质控可以读取")
    void outpatientValidateDraftIsScoped() throws Exception {
        long nonce = System.nanoTime();
        Chart chart = signedOutpatient(nonce);
        String body = """
                {"args":{"recordId":"%s"}}
                """.formatted(chart.recordId);
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/validate_emr_draft:execute")
                        .header("Authorization", token("2002", RoleCode.RESIDENT))
                        .header("Idempotency-Key", key("val-doc", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/validate_emr_draft:execute")
                        .header("Authorization", token("2010", RoleCode.HEAD_NURSE))
                        .header("Idempotency-Key", key("val-nurse", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/validate_emr_draft:execute")
                        .header("Authorization", token("2001", RoleCode.RESIDENT))
                        .header("Idempotency-Key", key("val-author", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")));
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/validate_emr_draft:execute")
                        .header("Authorization", token("9001", RoleCode.QC_OFFICER))
                        .header("Idempotency-Key", key("val-qc", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")));
    }

    @Test
    @DisplayName("意图解析和医嘱预审在首次成功后，外部端口失败时同键重放仍返回原结果")
    void replayKeepsSuccessWhenPortsFail() throws Exception {
        Admitted home = admit("10001", "IDEM");
        String resident = token("2001", RoleCode.RESIDENT, Set.of(home.wardId));
        String intentBody = "{\"utterance\":\"开立临时医嘱氯化钠\"}";
        String intentKey = key("replay-intent", System.nanoTime());
        MvcResult firstIntent = mockMvc.perform(post("/api/inpatient/v1/encounters/" + home.encounterId + "/ai/intents")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", intentKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(intentBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PARSED")))
                .andReturn();
        String intentId = objectMapper.readTree(firstIntent.getResponse().getContentAsString()).path("data").path("intentId").asText();
        failExternalPorts();
        try {
            mockMvc.perform(post("/api/inpatient/v1/encounters/" + home.encounterId + "/ai/intents")
                            .header("Authorization", resident)
                            .header("Idempotency-Key", intentKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(intentBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.intentId", is(intentId)))
                    .andExpect(jsonPath("$.data.status", is("PARSED")));
        } finally {
            reset(patientPort, pharmacyPort, aiPort);
        }

        long orderId = System.nanoTime();
        long itemId = orderId + 1;
        jdbcTemplate.update(
                "INSERT INTO inpatient_order (id, order_no, encounter_id, doctor_id, order_type, status, source, version) VALUES (?, ?, ?, 3001, 'STAT', 'DRAFT', 'MANUAL', 0)",
                orderId, "T4BF" + (orderId % 1000000000L), Long.parseLong(home.encounterId));
        jdbcTemplate.update(
                "INSERT INTO order_item (id, order_id, item_type, item_code, item_name, quantity, version) VALUES (?, ?, 'DRUG', 'NS', '氯化钠', 1, 0)",
                itemId, orderId);
        String reviewBody = "{\"orderId\":\"" + orderId + "\",\"focus\":\"过敏\"}";
        String reviewKey = key("replay-review", orderId);
        MvcResult firstReview = mockMvc.perform(post("/api/inpatient/v1/encounters/" + home.encounterId + "/ai/order-pre-reviews")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", reviewKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reviewBody))
                .andExpect(status().isOk())
                .andReturn();
        String recommendationId = objectMapper.readTree(firstReview.getResponse().getContentAsString())
                .path("data").path("recommendationId").asText();
        failExternalPorts();
        try {
            mockMvc.perform(post("/api/inpatient/v1/encounters/" + home.encounterId + "/ai/order-pre-reviews")
                            .header("Authorization", resident)
                            .header("Idempotency-Key", reviewKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(reviewBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.recommendationId", is(recommendationId)));
        } finally {
            reset(patientPort, pharmacyPort, aiPort);
        }
    }

    @Test
    @DisplayName("K-02 上传失败只写一条 FAILED 审计")
    void archiveUploadFailureIsAuditedOnce() throws Exception {
        long nonce = System.nanoTime();
        Chart chart = signedInpatient(nonce);
        String attending = token("2003", RoleCode.ATTENDING);
        MvcResult propose = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/propose_emr_archive:execute")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", key("once-propose", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"args":{"recordId":"%s","versionId":"%s","archiveType":"JSON"}}
                                """.formatted(chart.recordId, chart.versionId)))
                .andExpect(status().isOk())
                .andReturn();
        String confirmationId = objectMapper.readTree(propose.getResponse().getContentAsString())
                .path("data").path("confirmationId").asText();
        int before = count(
                "SELECT COUNT(*) FROM ai_tool_call WHERE encounter_id = ? AND tool_name = 'archive_emr_record' AND status = 'FAILED'",
                Long.parseLong(chart.encounterId));
        doThrow(new DomainExceptions.ExternalServiceException("模拟 COM-12 上传失败"))
                .when(filePort).uploadFile(any(FilePort.FileUpload.class), anyString());
        try {
            mockMvc.perform(post("/internal/inpatient/v1/ai/tools/archive_emr_record:execute")
                            .header("Authorization", attending)
                            .header("Idempotency-Key", key("once-archive", nonce))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"encounterId":"%s","args":{"recordId":"%s","versionId":"%s","archiveType":"JSON","encounterId":"%s"},"confirmationId":"%s"}
                                    """.formatted(chart.encounterId, chart.recordId, chart.versionId, chart.encounterId, confirmationId)))
                    .andExpect(status().isFailedDependency())
                    .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        } finally {
            reset(filePort);
        }
        assertThat(count(
                "SELECT COUNT(*) FROM ai_tool_call WHERE encounter_id = ? AND tool_name = 'archive_emr_record' AND status = 'FAILED'",
                Long.parseLong(chart.encounterId)
        )).isEqualTo(before + 1);
        assertThat(text(
                "SELECT status FROM ai_tool_call WHERE confirmation_id = ? AND tool_name = 'propose_emr_archive'",
                com.carelink.inpatient.application.common.ConfirmTokenHasher.hash(confirmationId)
        )).isEqualTo("PENDING_CONFIRM");
    }

    @Test
    @DisplayName("RAG 超时毫秒小于等于 0 时降级并保留空规范")
    void ragTimeoutZeroDegradesAfterDeadline() {
        RagKnowledgeService service = new RagKnowledgeService(null, null, null, null, objectMapper, 0L);
        RagRanking.Retrieval retrieval = service.retrieve("胸痛指南", null, null);
        assertThat(retrieval.degraded()).isTrue();
        assertThat(retrieval.guidelines()).isEmpty();
        assertThat(retrieval.degradeReason()).contains("超时");
    }

    private void failExternalPorts() {
        DomainExceptions.ExternalServiceException failure = new DomainExceptions.ExternalServiceException("模拟外部依赖失败");
        doThrow(failure).when(patientPort).getPatientBasic(anyString(), any());
        doThrow(failure).when(pharmacyPort).checkInteractions(any());
        doThrow(failure).when(aiPort).structured(any());
    }

    private void exportExpectConflict(Chart chart, String idempotencyKey) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + chart.recordId + "/export")
                        .header("Authorization", token("2003", RoleCode.ATTENDING))
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(exportBody(chart.versionId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    private Chart draftInpatient(long nonce) throws Exception {
        return inpatientChart(nonce, false);
    }

    private Chart signedInpatient(long nonce) throws Exception {
        return inpatientChart(nonce, true);
    }

    private Chart inpatientChart(long nonce, boolean sign) throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        String attending = token("2003", RoleCode.ATTENDING);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        MvcResult template = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key("tpl", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"GROK_T4BF_%d","recordType":"ADMISSION","name":"审查修复模板","templateVersion":"1.0","sectionSchema":{"sections":[{"code":"chiefComplaint","title":"主诉","required":true}]},"defaultContent":{"sections":[{"code":"chiefComplaint","title":"主诉","content":"","fields":{}}]},"status":"ACTIVE"}
                                """.formatted(nonce % 100000)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = field(template, "templateId");
        templateIds.add(Long.parseLong(templateId));
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("app", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"10001","sourceType":"INTERNAL","targetDepartmentId":"1001","applicantDepartmentId":"1001","admissionReason":"GROK-T4BF-%d"}
                                """.formatted(nonce)))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = field(application, "applicationId");
        applicationIds.add(Long.parseLong(applicationId));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("sub", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", key("acc", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = field(accepted, "encounterId");
        encounterIds.add(Long.parseLong(encounterId));
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("rec", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"templateId":"%s","recordType":"ADMISSION","title":"审查修复入院记录","recordDate":"2026-12-20"}
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = field(created, "recordId");
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("draft", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseVersionNo":1,"changeReason":"填写主诉","sections":[{"code":"chiefComplaint","title":"主诉","content":"胸闷1天","fields":{}}]}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(saved.getResponse().getContentAsString()).path("data");
        String versionId = data.path("currentVersionId").asText();
        if (sign) {
            mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/submit-review")
                            .header("Authorization", resident)
                            .header("Idempotency-Key", key("rev", nonce))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":" + data.path("version").asLong() + "}"))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                            .header("Authorization", attending)
                            .header("Idempotency-Key", key("sign", nonce))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"versionId":"%s","attestation":"确认签名","reviewed":true}
                                    """.formatted(versionId)))
                    .andExpect(status().isOk());
        }
        return new Chart(encounterId, recordId, versionId);
    }

    private Chart signedOutpatient(long nonce) throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String resident = token("2001", RoleCode.RESIDENT);
        MvcResult template = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key("op-tpl", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"GROK_T4BF_OP_%d","recordType":"OUTPATIENT_INITIAL","name":"审查修复门诊模板","templateVersion":"1.0","sectionSchema":{"sections":[{"code":"chiefComplaint","title":"主诉","required":true},{"code":"assessment","title":"初步诊断与处置","required":true}]},"status":"ACTIVE"}
                                """.formatted(nonce % 100000)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = field(template, "templateId");
        templateIds.add(Long.parseLong(templateId));
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/emr-records")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("op-rec", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"10001","templateId":"%s","recordType":"OUTPATIENT_INITIAL","title":"审查修复门诊病历","recordDate":"2026-12-20"}
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String recordId = field(created, "recordId");
        outpatientRecordIds.add(Long.parseLong(recordId));
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/emr-records/" + recordId + "/draft")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("op-draft", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"baseVersionNo":1,"changeReason":"门诊记录","sections":[{"code":"chiefComplaint","title":"主诉","content":"胸闷2天","fields":{}},{"code":"assessment","title":"初步诊断与处置","content":"拟诊冠心病。","fields":{}}]}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String versionId = objectMapper.readTree(saved.getResponse().getContentAsString()).path("data").path("currentVersionId").asText();
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key("op-sign", nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"门诊接诊医师核对无误确认签发","reviewed":true}
                                """.formatted(versionId)))
                .andExpect(status().isOk());
        return new Chart(null, recordId, versionId);
    }

    private Admitted admit(String patientId, String tag) throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        long nonce = System.nanoTime();
        long shortTag = Math.floorMod(nonce, 100000);
        MvcResult roomType = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key("rt-" + tag, nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_T4BF_%s_%d","typeName":"审查修复病房","bedCount":2,"dailyFee":100.00,"status":"ACTIVE"}
                                """.formatted(tag, shortTag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = field(roomType, "roomTypeId");
        roomTypeIds.add(Long.parseLong(roomTypeId));
        MvcResult ward = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key("ward-" + tag, nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"W-T4BF-%s-%d","wardName":"审查修复病区","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(tag, shortTag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = field(ward, "wardId");
        wardIds.add(Long.parseLong(wardId));
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", key("lay-" + tag, nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rooms":[{"roomNo":"601","roomTypeId":"%s","floorNo":"6F","genderRestriction":"MIXED","isolationLevel":"NONE","beds":[{"bedCode":"601-01","bedType":"STANDARD","status":"AVAILABLE"}]}]}
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = '601-01'", Long.class, Long.parseLong(wardId));
        String doctor = token("2001", RoleCode.RESIDENT, Set.of(wardId));
        String headNurse = token("2010", RoleCode.HEAD_NURSE, Set.of(wardId));
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key("ai-app-" + tag, nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"%s","sourceType":"INTERNAL","targetDepartmentId":"1001","applicantDepartmentId":"1001","preliminaryDiagnosisCode":"I20.0","preliminaryDiagnosisName":"不稳定型心绞痛","admissionReason":"GROK-T4BF-%s-%d"}
                                """.formatted(patientId, tag, nonce)))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = field(application, "applicationId");
        applicationIds.add(Long.parseLong(applicationId));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key("ai-sub-" + tag, nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", key("ai-acc-" + tag, nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = field(accepted, "encounterId");
        encounterIds.add(Long.parseLong(encounterId));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", key("ai-admit-" + tag, nonce))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return new Admitted(encounterId, wardId);
    }

    private void createAdmissionTemplate(String code) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", token("9001", RoleCode.ADMIN))
                        .header("Idempotency-Key", key("ai-tpl", System.nanoTime()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"%s","recordType":"ADMISSION","name":"审查修复生成模板","templateVersion":"1.0","sectionSchema":{"sections":[{"code":"chiefComplaint","title":"主诉","required":true},{"code":"presentIllness","title":"现病史","required":true},{"code":"allergyHistory","title":"过敏史","required":false}]},"defaultContent":{"sections":[{"code":"chiefComplaint","title":"主诉","content":"","fields":{}},{"code":"presentIllness","title":"现病史","content":"","fields":{}}]},"status":"ACTIVE"}
                                """.formatted(code)))
                .andExpect(status().isCreated())
                .andReturn();
        templateIds.add(Long.parseLong(field(created, "templateId")));
    }

    private EmrArchiveService service(FilePort files) {
        return new EmrArchiveService(
                emrRecordRepository,
                versionMapper,
                signatureMapper,
                archiveMapper,
                evidenceMapper,
                toolCallMapper,
                encounterRepository,
                wardRepository,
                files,
                staffPort,
                outpatientPort,
                idempotencyGuard,
                exportStore,
                objectMapper,
                sqlSession,
                transactionManager,
                clock
        );
    }

    private static FilePort throwingUpload(FilePort delegate) {
        return (FilePort) Proxy.newProxyInstance(
                FilePort.class.getClassLoader(),
                new Class<?>[]{FilePort.class},
                (proxy, method, args) -> {
                    if ("uploadFile".equals(method.getName())) {
                        throw new DomainExceptions.ExternalServiceException("模拟 COM-12 上传失败");
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        Throwable cause = ex.getCause();
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        throw new IllegalStateException(cause);
                    }
                }
        );
    }

    private void runAs(String userId, RoleCode role, Runnable action) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String token(String userId, RoleCode role) {
        return token(userId, role, Set.of("W01"));
    }

    private String token(String userId, RoleCode role, Set<String> wards) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String field(MvcResult result, String name) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path(name).asText();
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private int failedCount(String toolName) {
        return count("SELECT COUNT(*) FROM ai_tool_call WHERE tool_name = ? AND status = 'FAILED'", toolName);
    }

    private long latestFailedEncounter(String toolName) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT encounter_id FROM ai_tool_call WHERE tool_name = ? AND status = 'FAILED' ORDER BY id DESC LIMIT 1",
                Long.class, toolName);
        return value == null ? -1L : value;
    }

    private String text(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, String.class, args);
    }

    private static String key(String name, long nonce) {
        String value = "grok-t4bf-" + name + "-" + Long.toUnsignedString(nonce, 36);
        return value.length() <= 64 ? value : value.substring(0, 64);
    }

    private static String exportBody(String versionId) {
        return """
                {"versionId":"%s","format":"PDF","includeEvidence":false}
                """.formatted(versionId);
    }

    private static void assertNoSecrets(String text) {
        assertThat(text).doesNotContain(NAME).doesNotContain(PHONE).doesNotContain(ID_CARD);
    }

    private record Chart(String encounterId, String recordId, String versionId) {
    }

    private record Admitted(String encounterId, String wardId) {
    }
}
