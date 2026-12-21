package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T4D（G-09 + F-10 联动 + v1.4 新增 3 只读工具）问病四项拦截 422/50009、门诊/住院异步生成仅落 DRAFT、签名锁定 RECORD_SIGNED 契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ConsultationAiGenerationAndToolsContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> consultationIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> ragDocIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long cid : consultationIds) {
            jdbcTemplate.update("DELETE FROM ai_context_snapshot WHERE consultation_id = ?", cid);
            jdbcTemplate.update("DELETE FROM emr_ai_generation WHERE consultation_id = ?", cid);
            jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id IN (SELECT emr_record_id FROM consultation_record WHERE id = ? AND emr_record_id IS NOT NULL)", cid);
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id IN (SELECT emr_record_id FROM consultation_record WHERE id = ? AND emr_record_id IS NOT NULL))", cid);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN (SELECT emr_record_id FROM consultation_record WHERE id = ? AND emr_record_id IS NOT NULL)", cid);
            jdbcTemplate.update("DELETE FROM emr_record WHERE id IN (SELECT emr_record_id FROM consultation_record WHERE id = ? AND emr_record_id IS NOT NULL)", cid);
            jdbcTemplate.update("DELETE FROM consultation_record WHERE id = ?", cid);
        }
        jdbcTemplate.update("DELETE FROM ai_tool_call WHERE encounter_id = 0 AND tool_name IN ('get_emr_history', 'get_emr_template', 'search_rag_knowledge')");
        for (Long tplId : templateIds) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE id = ?", tplId);
        }
        for (Long docId : ragDocIds) {
            jdbcTemplate.update("DELETE FROM rag_knowledge_doc WHERE id = ?", docId);
        }
        consultationIds.clear();
        templateIds.clear();
        ragDocIds.clear();
    }

    private String tokenFor(String userId, RoleCode role, Set<String> wardIds) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wardIds, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("门诊 M-02 → G-09 缺项返 422/50009 → 补齐后 202 异步仅落 DRAFT 并回写 RECORD_GENERATED → F-10 签名锁定 RECORD_SIGNED")
    void outpatientConsultationToAiGenerationAndSignLock() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String doc3001 = tokenFor("2001", RoleCode.RESIDENT, Set.of("W01"));
        long nonce = System.nanoTime();
        String tplCode = "TPL_OP_G09_" + (nonce % 100000);

        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-g09-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "name": "门诊初诊病历模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "主诉", "required": true},
                                      {"code": "presentIllness", "title": "现病史", "required": true},
                                      {"code": "pastHistory", "title": "既往史", "required": true},
                                      {"code": "initialDiagnosis", "title": "初步诊断", "required": true}
                                    ]
                                  },
                                  "defaultContent": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "主诉", "content": "", "fields": {}},
                                      {"code": "presentIllness", "title": "现病史", "content": "", "fields": {}},
                                      {"code": "pastHistory", "title": "既往史", "content": "", "fields": {}},
                                      {"code": "initialDiagnosis", "title": "初步诊断", "content": "", "fields": {}}
                                    ]
                                  },
                                  "status": "ACTIVE"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isCreated())
                .andReturn();
        templateIds.add(Long.parseLong(objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText()));

        // 1. 仅填主诉保存门诊问诊（registration 50001）
        MvcResult save1 = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-g09-m02-1-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\": \"阵发性胸闷2天\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String consultationId = objectMapper.readTree(save1.getResponse().getContentAsString()).path("data").path("consultationId").asText();
        consultationIds.add(Long.parseLong(consultationId));

        // 2. 缺现病史/既往史/初步诊断调用 G-09 -> 必须返回 422 / 50009 且不创建任务
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-g09-incomplete-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code", is(ErrorCode.AI_OUTPUT_INVALID.getCode())));

        Integer gensBefore = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_ai_generation WHERE consultation_id = ?", Integer.class, Long.parseLong(consultationId));
        assertThat(gensBefore).isZero();

        // 3. 补齐四项必填后发起 G-09 -> 202 Accepted
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-g09-m02-2-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chiefComplaint": "阵发性胸闷2天",
                                  "presentIllness": "2天前劳累后出现胸闷，持续约5分钟可自行缓解。",
                                  "pastHistory": "无明确高血压及糖尿病史",
                                  "physicalExam": "心肺听诊未见明显异常",
                                  "initialDiagnosis": "胸闷待查：冠心病？",
                                  "version": 0
                                }
                                """))
                .andExpect(status().isOk());

        MvcResult genRes = mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-g09-start-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20",
                                  "instruction": "请根据门诊问诊整理初诊病历草稿"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.generationId", notNullValue()))
                .andExpect(jsonPath("$.data.consultationId", is(consultationId)))
                .andExpect(jsonPath("$.data.emrCategory", is("OUTPATIENT")))
                .andExpect(jsonPath("$.data.registrationId", is("50001")))
                .andReturn();
        String generationId = objectMapper.readTree(genRes.getResponse().getContentAsString()).path("data").path("generationId").asText();

        // 4. 轮询 G-02 至 SUCCEEDED
        JsonNode task = null;
        for (int i = 0; i < 50; i++) {
            MvcResult poll = mockMvc.perform(get("/api/inpatient/v1/ai/emr-generations/" + generationId)
                            .header("Authorization", doc3001))
                    .andExpect(status().isOk())
                    .andReturn();
            task = objectMapper.readTree(poll.getResponse().getContentAsString()).path("data");
            String st = task.path("status").asText();
            if ("SUCCEEDED".equals(st) || "FAILED".equals(st)) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(task).isNotNull();
        assertThat(task.path("status").asText()).isEqualTo("SUCCEEDED");
        String recordId = task.path("recordId").asText();
        String versionId = task.path("resultVersionId").asText();
        assertThat(recordId).isNotBlank();
        assertThat(versionId).isNotBlank();

        // 验证问诊自动回写 RECORD_GENERATED 且绑定 emrRecordId/aiGenerationId，病历仅 DRAFT
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("RECORD_GENERATED")))
                .andExpect(jsonPath("$.data.emrRecordId", is(recordId)))
                .andExpect(jsonPath("$.data.aiGenerationId", is(generationId)));

        String recStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM emr_record WHERE id = ?", String.class, Long.parseLong(recordId));
        assertThat(recStatus).isEqualTo("DRAFT");

        // 5. F-10 门诊接诊医生直签 -> 自动同步问诊状态为 RECORD_SIGNED（从此只读）
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + recordId + "/sign")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-g09-sign-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "versionId": "%s",
                                  "attestation": "已核实门诊问诊与AI草稿并签名",
                                  "reviewed": true
                                }
                                """.formatted(versionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SIGNED")));

        MvcResult afterSign = mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("RECORD_SIGNED")))
                .andReturn();
        int signedVer = objectMapper.readTree(afterSign.getResponse().getContentAsString()).path("data").path("version").asInt();

        // 签名后 M-02 更新与 G-09 再生成均被拦截 -> 409 / 50005
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-g09-edit-locked-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\": \"企图篡改已签名问诊\", \"version\": " + signedVer + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-g09-regen-locked-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("K-02 v1.4 新增 3 只读工具：get_emr_template / search_rag_knowledge / get_emr_history 正常执行并审计")
    void newReadToolsExecuteAndAudit() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String doc3001 = tokenFor("2001", RoleCode.RESIDENT, Set.of("W01"));
        long nonce = System.nanoTime();
        String tplCode = "TPL_TOOL_" + (nonce % 100000);

        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-tool-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "name": "工具测试门诊模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections": [{"code": "chiefComplaint", "title": "主诉", "required": true}]},
                                  "defaultContent": {"sections": [{"code": "chiefComplaint", "title": "主诉", "content": "", "fields": {}}]},
                                  "status": "ACTIVE"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isCreated())
                .andReturn();
        templateIds.add(Long.parseLong(objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText()));

        long docId = 9650001L + (nonce % 100000);
        jdbcTemplate.update(
                "INSERT INTO rag_knowledge_doc (id, doc_code, doc_title, source_type, version, abstract_text, icd_codes_json, risk_tags_json, authority_score, owner_dept, status) " +
                        "VALUES (?, ?, '胸痛评估诊疗规范', 'GUIDELINE', '2026.1', '急性胸痛急诊心电图与肌钙蛋白评估路径', '[\"I20.0\"]', '[\"胸痛\",\"心绞痛\"]', 0.950, '质控科', 'ACTIVE')",
                docId, "DOC-TOOL-" + docId);
        ragDocIds.add(docId);

        // 1. get_emr_template
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_template:execute")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-k02-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\": {\"recordType\": \"OUTPATIENT_INITIAL\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")))
                .andExpect(jsonPath("$.data.toolCallId", notNullValue()));

        // 2. search_rag_knowledge
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/search_rag_knowledge:execute")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-k02-rag-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\": {\"query\": \"胸痛心绞痛评估规范\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")))
                .andExpect(jsonPath("$.data.toolCallId", notNullValue()));

        // 3. get_emr_history（先建立 doc3001 对患者 10001 的合法门诊接诊问诊关系，再查询病史）
        MvcResult relRes = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-tool-rel-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\": \"胸闷复诊建立接诊关系\"}"))
                .andExpect(status().isOk())
                .andReturn();
        consultationIds.add(Long.parseLong(objectMapper.readTree(relRes.getResponse().getContentAsString()).path("data").path("consultationId").asText()));

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/get_emr_history:execute")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-k02-hist-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"args\": {\"patientId\": \"10001\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUCCEEDED")))
                .andExpect(jsonPath("$.data.toolCallId", notNullValue()));
    }
}
