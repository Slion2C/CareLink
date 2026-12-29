package com.carelink.inpatient.application.consultation;

import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.application.port.AiPort.InpatientAiScene;
import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationSaveRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.stub.StubAiPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T4D 回归：住院问诊生成后签名锁定、生成失败不改原文、同键重放、写事务回滚、生成场景工具白名单。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsultationT4dRegressionTest {

    private static final String NAME = "张心内";
    private static final String PHONE = "13812345678";
    private static final String ID_CARD = "110101199001011234";

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AiToolService tools;
    @Autowired private ConsultationRecordMapper consultationMapper;
    @Autowired private ConsultationAccess consultationAccess;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;
    @SpyBean private StubAiPort aiPort;
    @SpyBean private StubOutpatientPort outpatientPort;
    @SpyBean private StubStaffPort staffPort;
    @SpyBean private StubPatientPort patientPort;

    private final List<Long> consultationIds = new ArrayList<>();
    private final List<String> templateCodes = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        reset(aiPort, outpatientPort, staffPort, patientPort);
        for (Long consultationId : consultationIds) {
            deleteConsultation(consultationId);
        }
        consultationIds.clear();
        jdbcTemplate.queryForList(
                "SELECT id FROM consultation_record WHERE registration_id = 50001",
                Long.class
        ).forEach(this::deleteConsultation);
        for (String code : templateCodes) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE code = ?", code);
        }
        templateCodes.clear();
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason = 'T4D住院问诊'",
                Long.class
        ).forEach(this::deleteApplication);
    }

    @Test
    @DisplayName("两次编辑同一问诊：旧版本不能覆盖已保存的主诉")
    void staleConsultationEditPreservesLatestComplaint() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        String url = "/api/inpatient/v1/outpatient-visits/50001/consultation";
        String key = "consult-edit-" + System.nanoTime();
        MvcResult first = mockMvc.perform(put(url).header("Authorization", doctor)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"初次记录\"}"))
                .andExpect(status().isOk()).andReturn();
        long id = Long.parseLong(text(first, "consultationId"));
        consultationIds.add(id);
        int version = Integer.parseInt(text(first, "version"));
        mockMvc.perform(put(url).header("Authorization", doctor)
                        .header("Idempotency-Key", key + "-update").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"复核记录\",\"version\":" + version + "}"))
                .andExpect(status().isOk());
        mockMvc.perform(put(url).header("Authorization", doctor)
                        .header("Idempotency-Key", key + "-late").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"过期记录\",\"version\":" + version + "}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code", is(50007)));
        mockMvc.perform(get(url).header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.chiefComplaint", is("复核记录")))
                .andExpect(jsonPath("$.data.version", is(version + 1)));
    }

    @Test
    @DisplayName("EMR_GENERATION 白名单拒绝写工具和床位候选")
    void emrGenerationWhitelistBlocksWriteAndBedTools() {
        tools.assertEmrGenerationAllowed("get_emr_history");
        tools.assertEmrGenerationAllowed("get_emr_template");
        tools.assertEmrGenerationAllowed("search_rag_knowledge");
        assertThatThrownBy(() -> tools.assertEmrGenerationAllowed("propose_emr_archive"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> tools.assertEmrGenerationAllowed("archive_emr_record"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> tools.assertEmrGenerationAllowed("get_bed_candidates"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    @DisplayName("住院问诊生成草稿后签名锁定，再次保存和生成返回 409")
    void inpatientConsultationGenerationThenSignLocksRecord() throws Exception {
        long nonce = System.nanoTime();
        String admin = token("9001", RoleCode.ADMIN, Set.of(), "1001");
        String headNurse = token("2010", RoleCode.HEAD_NURSE, Set.of("W01"), "1001");
        String attending = token("2003", RoleCode.ATTENDING, Set.of("W01"), "1001");
        String encounterId = admit(admin, headNurse, attending, nonce);
        String wardToken = token("2003", RoleCode.ATTENDING, Set.of(encounterWard(encounterId)), "1001");
        String templateCode = "TPL_T4D_IP_" + (nonce % 100000);
        createTemplate(admin, templateCode, "ADMISSION", "idem-t4d-ip-tpl-" + nonce);

        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", wardToken)
                        .header("Idempotency-Key", "grok-t4d-ip-save-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chiefComplaint": "阵发性心悸2天",
                                  "presentIllness": "2天前无明显诱因出现心悸。",
                                  "pastHistory": "否认高血压",
                                  "initialDiagnosis": "心律失常待查"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.emrCategory", is("INPATIENT")))
                .andReturn();
        String consultationId = text(saved, "consultationId");
        consultationIds.add(Long.parseLong(consultationId));

        MvcResult generated = mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", wardToken)
                        .header("Idempotency-Key", "grok-t4d-ip-gen-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "ADMISSION",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20",
                                  "instruction": "根据住院问诊整理入院记录草稿"
                                }
                                """.formatted(templateCode)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.consultationId", is(consultationId)))
                .andExpect(jsonPath("$.data.emrCategory", is("INPATIENT")))
                .andExpect(jsonPath("$.data.encounterId", is(encounterId)))
                .andReturn();
        String generationId = text(generated, "generationId");
        JsonNode task = poll(wardToken, generationId);
        assertThat(task.path("status").asText()).isEqualTo("SUCCEEDED");
        String recordId = task.path("recordId").asText();
        String versionId = task.path("resultVersionId").asText();

        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", wardToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("RECORD_GENERATED")))
                .andExpect(jsonPath("$.data.emrRecordId", is(recordId)));

        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", wardToken)
                        .header("Idempotency-Key", "grok-t4d-ip-sign-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"已核实住院问诊与草稿并签名","reviewed":true}
                                """.formatted(versionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")));

        MvcResult locked = mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", wardToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("RECORD_SIGNED")))
                .andReturn();
        int version = objectMapper.readTree(locked.getResponse().getContentAsString()).path("data").path("version").asInt();

        mockMvc.perform(put("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", wardToken)
                        .header("Idempotency-Key", "grok-t4d-ip-locked-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"企图修改\",\"version\":" + version + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", wardToken)
                        .header("Idempotency-Key", "grok-t4d-ip-regen-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"recordType":"ADMISSION","templateCode":"%s","recordDate":"2026-12-20"}
                                """.formatted(templateCode)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("AI 生成失败不改问诊原文和状态")
    void generationFailureLeavesConsultationText() throws Exception {
        long nonce = System.nanoTime();
        String doctor = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        String admin = token("9001", RoleCode.ADMIN, Set.of(), "1001");
        String templateCode = "TPL_T4D_FAIL_" + (nonce % 100000);
        createTemplate(admin, templateCode, "OUTPATIENT_INITIAL", "idem-t4d-fail-tpl-" + nonce);
        String body = """
                {
                  "chiefComplaint": "失败前主诉",
                  "presentIllness": "失败前现病史",
                  "pastHistory": "失败前既往史",
                  "initialDiagnosis": "失败前初步诊断"
                }
                """;
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-fail-save-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = text(saved, "consultationId");
        consultationIds.add(Long.parseLong(consultationId));
        doThrow(new IllegalStateException("模拟模型失败")).when(aiPort).structured(any());

        MvcResult generated = mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-fail-gen-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"recordType":"OUTPATIENT_INITIAL","templateCode":"%s","recordDate":"2026-12-20"}
                                """.formatted(templateCode)))
                .andExpect(status().isAccepted())
                .andReturn();
        JsonNode task = poll(doctor, text(generated, "generationId"));
        assertThat(task.path("status").asText()).isEqualTo("FAILED");

        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SAVED")))
                .andExpect(jsonPath("$.data.chiefComplaint", is("失败前主诉")))
                .andExpect(jsonPath("$.data.presentIllness", is("失败前现病史")));
    }

    @Test
    @DisplayName("同键重放在外部端口失败后仍返回第一次的成功结果")
    void replayKeepsSavedConsultationWhenPortsFail() throws Exception {
        long nonce = System.nanoTime();
        String doctor = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        String key = "grok-t4d-replay-" + nonce;
        String body = "{\"chiefComplaint\":\"重放主诉\"}";
        MvcResult first = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = text(first, "consultationId");
        consultationIds.add(Long.parseLong(consultationId));
        clearInvocations(outpatientPort, staffPort);
        doThrow(new IllegalStateException("挂号端口失败"))
                .when(outpatientPort).getRegistrationSummary(anyString(), nullable(String.class));
        doThrow(new IllegalStateException("人员端口失败")).when(staffPort).getDoctorByUser(anyString());

        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.consultationId", is(consultationId)))
                .andExpect(jsonPath("$.data.chiefComplaint", is("重放主诉")));
        verify(outpatientPort, never()).getRegistrationSummary(anyString(), nullable(String.class));
        verify(staffPort, never()).getDoctorByUser(anyString());
    }

    @Test
    @DisplayName("问诊更新写到一半失败时原文回滚")
    void updateRollsBackWhenWriteFails() throws Exception {
        long nonce = System.nanoTime();
        String doctor = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-rb-save-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"回滚前主诉\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = text(saved, "consultationId");
        consultationIds.add(Long.parseLong(consultationId));
        ConsultationCommandService local = new ConsultationCommandService(
                throwingUpdate(consultationMapper),
                consultationAccess,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                transactionManager
        );
        runAs("2001", RoleCode.RESIDENT, () -> assertThatThrownBy(() -> local.saveOutpatient(
                "50001",
                "grok-t4d-rb-upd-" + nonce,
                new ConsultationSaveRequest("回滚后主诉", null, null, null, null, null, 0L)
        )).isInstanceOf(IllegalStateException.class));

        String complaint = jdbcTemplate.queryForObject(
                "SELECT chief_complaint FROM consultation_record WHERE id = ?",
                String.class,
                Long.parseLong(consultationId));
        assertThat(complaint).isEqualTo("回滚前主诉");
    }

    @Test
    @DisplayName("仅传 patientId 时跨科室医生、非接诊医生和护士不能读病史")
    void patientScopedToolsRejectUnrelatedClinicians() throws Exception {
        long nonce = System.nanoTime();
        String owner = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-scope-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"建立接诊关系\"}"))
                .andExpect(status().isOk())
                .andReturn();
        consultationIds.add(Long.parseLong(text(saved, "consultationId")));
        String otherDoctor = token("2002", RoleCode.RESIDENT, Set.of("W-NONE"), "1002");
        String nurse = token("2011", RoleCode.NURSE, Set.of("W-NONE"), "9999");
        int seq = 0;
        for (String denied : new String[]{otherDoctor, nurse}) {
            seq++;
            mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                            .header("Authorization", denied)
                            .header("Idempotency-Key", "grok-t4d-hd-" + seq + "-" + (nonce % 100000))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"args\":{\"patientId\":\"10001\"}}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
            mockMvc.perform(post("/internal/inpatient/v1/ai/tools/search_rag_knowledge:execute")
                            .header("Authorization", denied)
                            .header("Idempotency-Key", "grok-t4d-rd-" + seq + "-" + (nonce % 100000))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"args\":{\"query\":\"胸痛\",\"patientId\":\"10001\"}}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-hist-ok-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"patientId\":\"10001\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")));
    }

    @Test
    @DisplayName("patientId 工具审计不保留患者姓名、手机号和证件号")
    void toolAuditRedactsPatientIdentifiers() throws Exception {
        long nonce = System.nanoTime();
        String owner = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        String admin = token("9001", RoleCode.ADMIN, Set.of(), "1001");
        String templateCode = "TPL_T4D_PII_" + (nonce % 100000);
        long templateId = createTemplate(admin, templateCode, "OUTPATIENT_INITIAL", "idem-t4d-pii-tpl-" + nonce);
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-pii-rel-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"接诊关系\"}"))
                .andExpect(status().isOk())
                .andReturn();
        consultationIds.add(Long.parseLong(text(saved, "consultationId")));
        long recordId = 880000000000L + (nonce % 100000);
        jdbcTemplate.update(
                "INSERT INTO emr_record (id, record_no, patient_id, emr_category, registration_id, record_type, title, record_date, record_seq, template_id, template_version, author_doctor_id, department_id, status) "
                        + "VALUES (?, ?, 10001, 'OUTPATIENT', 50001, 'OUTPATIENT_INITIAL', ?, DATE '2026-12-20', ?, ?, '1.0', 3001, 1001, 'DRAFT')",
                recordId, "EMR-T4D-" + recordId, NAME + " " + PHONE + " " + ID_CARD, (int) (nonce % 1000) + 3, templateId);
        String query = "评估 " + NAME + " " + PHONE + " " + ID_CARD;
        MvcResult history = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-pii-hist-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"patientId\":\"10001\"}}"))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult search = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/search_rag_knowledge:execute")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-pii-rag-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"query\":\"" + query + "\",\"patientId\":\"10001\"}}"))
                .andExpect(status().isOk())
                .andReturn();
        assertNoPlainIdentifiers(text(history, "toolCallId"));
        assertNoPlainIdentifiers(text(search, "toolCallId"));
        jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", recordId);

        doThrow(new DomainExceptions.ExternalServiceException("患者档案不可用"))
                .when(patientPort).getPatientBasic(anyString(), any());
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/search_rag_knowledge:execute")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-pii-fail-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"query\":\"" + query + "\",\"patientId\":\"10001\"}}"))
                .andExpect(status().isFailedDependency());
        String failedArgs = jdbcTemplate.queryForObject(
                "SELECT request_args_json FROM ai_tool_call WHERE tool_name = 'search_rag_knowledge' ORDER BY id DESC LIMIT 1",
                String.class);
        assertThat(failedArgs).doesNotContain(NAME).doesNotContain(PHONE).doesNotContain(ID_CARD);
        assertThat(failedArgs).contains("redacted");
    }

    @Test
    @DisplayName("encounterId 档案失败时工具失败且审计为脱敏占位，未知工具也不留姓名")
    void encounterSecretFailureAndUnknownToolStayRedacted() throws Exception {
        long nonce = System.nanoTime();
        String admin = token("9001", RoleCode.ADMIN, Set.of(), "1001");
        String owner = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/not_a_real_tool:execute")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-unk-" + (nonce % 100000))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"patientId\":\"10001\",\"query\":\"评估 " + NAME + " " + PHONE + "\"}}"))
                .andExpect(status().isNotFound());
        String unknownArgs = jdbcTemplate.queryForObject(
                "SELECT request_args_json FROM ai_tool_call WHERE tool_name = 'not_a_real_tool' ORDER BY id DESC LIMIT 1",
                String.class);
        assertThat(unknownArgs).doesNotContain(NAME).doesNotContain(PHONE);
        jdbcTemplate.update("DELETE FROM ai_tool_call WHERE tool_name = 'not_a_real_tool'");

        String encounterId = admit(admin, token("2010", RoleCode.HEAD_NURSE, Set.of("W01"), "1001"), owner, nonce);
        String doctor = token("2001", RoleCode.RESIDENT, Set.of(encounterWard(encounterId)), "1001");
        doThrow(new DomainExceptions.ExternalServiceException("患者档案不可用"))
                .when(patientPort).getPatientBasic(anyString(), any());
        String body = mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-enc-" + (nonce % 100000))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"encounterId\":\"" + encounterId + "\"}}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(body).doesNotContain(NAME);
        String requestArgs = jdbcTemplate.queryForObject(
                "SELECT CAST(request_args_json AS VARCHAR) FROM ai_tool_call WHERE tool_name = 'get_emr_history' AND encounter_id = ? ORDER BY id DESC LIMIT 1",
                String.class, Long.parseLong(encounterId));
        String responseSummary = jdbcTemplate.queryForObject(
                "SELECT CAST(response_summary_json AS VARCHAR) FROM ai_tool_call WHERE tool_name = 'get_emr_history' AND encounter_id = ? ORDER BY id DESC LIMIT 1",
                String.class, Long.parseLong(encounterId));
        assertThat(requestArgs).doesNotContain(NAME).contains("redacted");
        assertThat(responseSummary).doesNotContain(NAME).contains("redacted");
    }

    @Test
    @DisplayName("G-09 把脱敏后的规范和病史送进生成请求，指令也不留医生身份")
    void generationRequestIncludesRedactedRetrieval() throws Exception {
        long nonce = System.nanoTime();
        String doctor = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        String admin = token("9001", RoleCode.ADMIN, Set.of(), "1001");
        String templateCode = "TPL_T4D_RAG_" + (nonce % 100000);
        createTemplate(admin, templateCode, "OUTPATIENT_INITIAL", "idem-t4d-rag-tpl-" + nonce);
        long docId = 9660001L + (nonce % 100000);
        jdbcTemplate.update(
                "INSERT INTO rag_knowledge_doc (id, doc_code, doc_title, source_type, version, abstract_text, icd_codes_json, risk_tags_json, authority_score, owner_dept, status) "
                        + "VALUES (?, ?, '胸痛', 'GUIDELINE', '2026.1', '胸痛', '[\"胸痛\"]', '[\"胸痛\"]', 0.950, '质控科', 'ACTIVE')",
                docId, "DOC-T4D-" + docId);
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-rag-save-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chiefComplaint": "胸痛伴%s",
                                  "presentIllness": "电话%s 证件%s",
                                  "pastHistory": "无",
                                  "initialDiagnosis": "胸痛待查"
                                }
                                """.formatted(NAME, PHONE, ID_CARD)))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = text(saved, "consultationId");
        consultationIds.add(Long.parseLong(consultationId));
        clearInvocations(aiPort);
        String key = "grok-t4d-rag-gen-" + nonce;
        MvcResult generated = mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20",
                                  "instruction": "整理胸痛诊疗规范，王建军 EMP-3001"
                                }
                                """.formatted(templateCode)))
                .andExpect(status().isAccepted())
                .andReturn();
        String generationId = text(generated, "generationId");
        String storedInstruction = jdbcTemplate.queryForObject(
                "SELECT instruction FROM emr_ai_generation WHERE id = ?", String.class, Long.parseLong(generationId));
        assertThat(storedInstruction).doesNotContain(NAME).doesNotContain(PHONE).doesNotContain(ID_CARD)
                .doesNotContain("王建军").doesNotContain("EMP-3001");
        JsonNode task = poll(doctor, generationId);
        assertThat(task.path("status").asText()).isEqualTo("SUCCEEDED");
        ArgumentCaptor<AiStructuredRequest> captor = ArgumentCaptor.forClass(AiStructuredRequest.class);
        verify(aiPort, atLeastOnce()).structured(captor.capture());
        AiStructuredRequest request = captor.getAllValues().stream()
                .filter(item -> item.sceneCode() == InpatientAiScene.EMR_GENERATION)
                .reduce((left, right) -> right)
                .orElseThrow();
        JsonNode input = request.input();
        assertThat(input.path("guidelineHits").isArray()).isTrue();
        assertThat(input.path("guidelineHits").size()).isPositive();
        assertThat(input.path("history").isArray()).isTrue();
        assertThat(input.path("ragDegraded").isBoolean()).isTrue();
        assertThat(input.path("diagnosticMissing").asBoolean()).isTrue();
        String allowed = input.path("allowedTools").toString();
        assertThat(allowed).doesNotContain("propose_emr_archive")
                .doesNotContain("archive_emr_record")
                .doesNotContain("get_bed_candidates");
        String raw = input.toString();
        assertThat(raw).doesNotContain(NAME).doesNotContain(PHONE).doesNotContain(ID_CARD)
                .doesNotContain("王建军").doesNotContain("EMP-3001");
        jdbcTemplate.update("DELETE FROM rag_knowledge_doc WHERE id = ?", docId);

        clearInvocations(outpatientPort, staffPort, patientPort, aiPort);
        doThrow(new IllegalStateException("挂号端口失败"))
                .when(outpatientPort).getRegistrationSummary(anyString(), nullable(String.class));
        doThrow(new IllegalStateException("人员端口失败")).when(staffPort).getDoctorByUser(anyString());
        doThrow(new IllegalStateException("患者端口失败")).when(patientPort).getPatientBasic(anyString(), any());
        doThrow(new IllegalStateException("模型端口失败")).when(aiPort).structured(any());
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20",
                                  "instruction": "整理胸痛诊疗规范，王建军 EMP-3001"
                                }
                                """.formatted(templateCode)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.generationId", is(generationId)));
        verify(outpatientPort, never()).getRegistrationSummary(anyString(), nullable(String.class));
        verify(staffPort, never()).getDoctorByUser(anyString());
        verify(patientPort, never()).getPatientBasic(anyString(), any());
        verify(aiPort, never()).structured(any());
    }

    @Test
    @DisplayName("未授权医生先得到 403，看不到问诊已签名或模板不存在")
    void unauthorizedGenerationDoesNotLeakState() throws Exception {
        long nonce = System.nanoTime();
        String owner = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        String other = token("2002", RoleCode.RESIDENT, Set.of("W-NONE"), "1002");
        MvcResult saved = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-leak-save-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"只有主诉\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = text(saved, "consultationId");
        consultationIds.add(Long.parseLong(consultationId));
        String body = """
                {"recordType":"OUTPATIENT_INITIAL","templateCode":"MISSING_%s","recordDate":"2026-12-20"}
                """.formatted(nonce);
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", other)
                        .header("Idempotency-Key", "grok-t4d-leak-other-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        jdbcTemplate.update("UPDATE consultation_record SET status = 'RECORD_SIGNED' WHERE id = ?", Long.parseLong(consultationId));
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", other)
                        .header("Idempotency-Key", "grok-t4d-leak-signed-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", owner)
                        .header("Idempotency-Key", "grok-t4d-leak-owner-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("新工具拒绝缺参和多余字段")
    void newToolSchemasRejectMissingAndUnknownFields() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        long nonce = System.nanoTime();
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_template:execute")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-schema-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/search_rag_knowledge:execute")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-schema-rag-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{\"query\":\"胸痛\",\"extra\":\"no\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "grok-t4d-schema-hist-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
    }

    private void assertNoPlainIdentifiers(String toolCallId) {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT request_args_json, response_summary_json FROM ai_tool_call WHERE id = ?",
                Long.parseLong(toolCallId));
        String args = String.valueOf(row.get("request_args_json"));
        String summary = String.valueOf(row.get("response_summary_json"));
        assertThat(args).doesNotContain(NAME).doesNotContain(PHONE).doesNotContain(ID_CARD);
        assertThat(summary).doesNotContain(NAME).doesNotContain(PHONE).doesNotContain(ID_CARD);
    }

    private JsonNode poll(String authorization, String generationId) throws Exception {
        JsonNode task = null;
        for (int i = 0; i < 50; i++) {
            MvcResult poll = mockMvc.perform(get("/api/inpatient/v1/ai/emr-generations/" + generationId)
                            .header("Authorization", authorization))
                    .andExpect(status().isOk())
                    .andReturn();
            task = objectMapper.readTree(poll.getResponse().getContentAsString()).path("data");
            String status = task.path("status").asText();
            if ("SUCCEEDED".equals(status) || "FAILED".equals(status)) {
                return task;
            }
            Thread.sleep(100);
        }
        return task;
    }

    private String admit(String admin, String headNurse, String attending, long nonce) throws Exception {
        String roomCode = "RT_T4D_" + (nonce % 100000);
        String wardCode = "W-T4D-" + (nonce % 100000);
        MvcResult room = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "grok-t4d-rt-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeCode\":\"" + roomCode + "\",\"typeName\":\"问诊回归\",\"bedCount\":2,\"dailyFee\":80.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = text(room, "roomTypeId");
        MvcResult ward = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "grok-t4d-ward-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardCode\":\"" + wardCode + "\",\"wardName\":\"问诊回归病区\",\"departmentId\":\"1001\",\"genderPolicy\":\"MIXED\",\"isolationSupported\":false,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = text(ward, "wardId");
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "grok-t4d-lay-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rooms\":[{\"roomNo\":\"801\",\"roomTypeId\":\"" + roomTypeId + "\",\"floorNo\":\"8F\",\"genderRestriction\":\"MIXED\",\"isolationLevel\":\"NONE\",\"beds\":[{\"bedCode\":\"801-01\",\"bedType\":\"STANDARD\",\"status\":\"AVAILABLE\"}]}]}"))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = '801-01'", Long.class, Long.parseLong(wardId));
        String resident = token("2001", RoleCode.RESIDENT, Set.of(wardId), "1001");
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "grok-t4d-app-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientId\":\"10001\",\"sourceType\":\"INTERNAL\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"T4D住院问诊\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = text(application, "applicationId");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "grok-t4d-sub-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        String nurse = token("2010", RoleCode.HEAD_NURSE, Set.of(wardId), "1001");
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "grok-t4d-acc-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = text(accepted, "encounterId");
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "grok-t4d-admit-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "grok-t4d-doc-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\":\"3003\",\"role\":\"ATTENDING\",\"source\":\"MANUAL\"}"))
                .andExpect(status().isCreated());
        return encounterId;
    }

    private String encounterWard(String encounterId) {
        Long wardId = jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE id = ?", Long.class, Long.parseLong(encounterId));
        return Long.toString(wardId);
    }

    private long createTemplate(String admin, String code, String recordType, String idempotencyKey) throws Exception {
        templateCodes.add(code);
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "%s",
                                  "name": "问诊回归模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [
                                    {"code": "chiefComplaint", "title": "主诉", "required": true},
                                    {"code": "presentIllness", "title": "现病史", "required": true},
                                    {"code": "pastHistory", "title": "既往史", "required": true},
                                    {"code": "initialDiagnosis", "title": "初步诊断", "required": true}
                                  ]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(code, recordType)))
                .andExpect(status().isCreated())
                .andReturn();
        return Long.parseLong(text(created, "templateId"));
    }

    private void deleteConsultation(long consultationId) {
        List<Long> recordIds = jdbcTemplate.queryForList(
                "SELECT emr_record_id FROM consultation_record WHERE id = ? AND emr_record_id IS NOT NULL",
                Long.class,
                consultationId);
        jdbcTemplate.update("DELETE FROM ai_context_snapshot WHERE consultation_id = ?", consultationId);
        jdbcTemplate.update("DELETE FROM emr_ai_generation WHERE consultation_id = ?", consultationId);
        for (Long recordId : recordIds) {
            jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id = ?)", recordId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", recordId);
        }
        jdbcTemplate.update("DELETE FROM consultation_record WHERE id = ?", consultationId);
    }

    private void deleteApplication(long applicationId) {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId
        ).forEach(encounterId -> {
            jdbcTemplate.queryForList(
                    "SELECT id FROM consultation_record WHERE encounter_id = ?", Long.class, encounterId
            ).forEach(this::deleteConsultation);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("UPDATE bed SET status = 'AVAILABLE', current_encounter_id = NULL WHERE current_encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        });
        jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", applicationId);
    }

    private static ConsultationRecordMapper throwingUpdate(ConsultationRecordMapper delegate) {
        return (ConsultationRecordMapper) Proxy.newProxyInstance(
                ConsultationRecordMapper.class.getClassLoader(),
                new Class<?>[]{ConsultationRecordMapper.class},
                (proxy, method, args) -> {
                    if ("updateById".equals(method.getName())) {
                        try {
                            method.invoke(delegate, args);
                        } catch (InvocationTargetException ex) {
                            throw unwrap(ex);
                        }
                        throw new IllegalStateException("模拟问诊更新失败");
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        throw unwrap(ex);
                    }
                }
        );
    }

    private static RuntimeException unwrap(InvocationTargetException ex) {
        Throwable cause = ex.getCause();
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause);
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

    private String token(String userId, RoleCode role, Set<String> wards, String departmentId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, departmentId, "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String text(MvcResult result, String field) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path(field).asText();
    }
}
