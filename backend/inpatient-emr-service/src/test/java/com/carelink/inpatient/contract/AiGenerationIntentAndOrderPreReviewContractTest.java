package com.carelink.inpatient.contract;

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
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T4B 模块 G（G-01~G-08）异步 AI 病历生成（202 + 仅落 DRAFT + 脱敏快照）、医生意图勾选执行与拒绝、AI 医嘱安全预审契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiGenerationIntentAndOrderPreReviewContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long encId : encounterIds) {
            jdbcTemplate.update("DELETE FROM ai_tool_call WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM ai_context_snapshot WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM emr_ai_generation WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM doctor_intent WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM patient_pathway_item WHERE patient_pathway_id IN (SELECT id FROM patient_pathway WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM patient_pathway WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM emr_evidence WHERE version_id IN (SELECT id FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?))", encId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM order_item WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encId);
        }
        for (Long appId : applicationIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long tplId : templateIds) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE id = ?", tplId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long rtId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", rtId);
        }
        encounterIds.clear();
        applicationIds.clear();
        templateIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
    }

    private String tokenFor(String userId, RoleCode role) {
        return tokenFor(userId, role, Set.of("W01"));
    }

    private String tokenFor(String userId, RoleCode role, Set<String> wardIds) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wardIds, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private record AdmittedContext(String encounterId, String wardId) {
    }

    private String createTemplate(String admin, String code) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ai-tpl-" + code + "-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "ADMISSION",
                                  "name": "AI生成测试模板",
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
        String id = objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("templateId").asText();
        templateIds.add(Long.parseLong(id));
        return id;
    }

    private AdmittedContext createEncounter(String patientId, String tag) throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        long nonce = System.nanoTime();
        long shortTag = nonce % 100000;

        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ai-rt-" + tag + "-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "RT_AI_%s_%d",
                                  "typeName": "AI测试病房型",
                                  "bedCount": 2,
                                  "dailyFee": 100.00,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag, shortTag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ai-ward-" + tag + "-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-AI-%s-%d",
                                  "wardName": "心内AI测试病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag, shortTag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
        wardIds.add(Long.parseLong(wardId));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ai-lay-" + tag + "-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "601",
                                      "roomTypeId": "%s",
                                      "floorNo": "6F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [
                                        {"bedCode": "601-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '601-01'", Long.class, Long.parseLong(wardId));

        String doctor = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardId));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ai-app-" + tag + "-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "preliminaryDiagnosisCode": "I20.0",
                                  "preliminaryDiagnosisName": "不稳定型心绞痛",
                                  "admissionReason": "AI 助手契约测试"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ai-sub-" + tag + "-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ai-acc-" + tag + "-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        encounterIds.add(Long.parseLong(encounterId));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ai-admit-" + tag + "-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\": \"" + bedId + "\"}"))
                .andExpect(status().isOk());

        return new AdmittedContext(encounterId, wardId);
    }

    @Test
    @DisplayName("G-01~G-03：发起 AI 病历异步生成返 HTTP 202、轮询 SUCCEEDED 仅生成 DRAFT 草稿与脱敏上下文快照、支持取消")
    void aiEmrGenerationAsyncDraftAndCancel() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);

        String tplCode = "TPL_AI_G01_" + (System.nanoTime() % 100000);
        createTemplate(admin, tplCode);
        AdmittedContext admitted = createEncounter("10001", "G01");
        String encounterId = admitted.encounterId();
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(admitted.wardId()));

        // 1. G-01 发起异步生成 -> 必须返 HTTP 202 Accepted
        MvcResult genRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/ai/emr-generations")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g01-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "ADMISSION",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-20",
                                  "instruction": "请结合入院诊断与过敏史起草入院记录初稿"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.generationId", notNullValue()))
                .andReturn();
        String generationId = objectMapper.readTree(genRes.getResponse().getContentAsString())
                .path("data").path("generationId").asText();

        // 2. G-02 轮询直至完成（最多等 5 秒）
        JsonNode task = null;
        for (int i = 0; i < 50; i++) {
            MvcResult poll = mockMvc.perform(get("/api/inpatient/v1/ai/emr-generations/" + generationId)
                            .header("Authorization", resident))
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
        String resultVersionId = task.path("resultVersionId").asText();
        String recordId = task.path("recordId").asText();
        assertThat(resultVersionId).isNotBlank();
        assertThat(recordId).isNotBlank();

        // 3. 验证仅落 DRAFT 草稿版本且脱敏上下文快照不含患者明文姓名
        String recStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM emr_record WHERE id = ?", String.class, Long.parseLong(recordId));
        String verStatus = jdbcTemplate.queryForObject(
                "SELECT version_status FROM emr_record_version WHERE id = ?", String.class, Long.parseLong(resultVersionId));
        String verSource = jdbcTemplate.queryForObject(
                "SELECT source FROM emr_record_version WHERE id = ?", String.class, Long.parseLong(resultVersionId));
        assertThat(recStatus).isEqualTo("DRAFT");
        assertThat(verStatus).isEqualTo("DRAFT");
        assertThat(verSource).isEqualTo("AI_GENERATED");

        String manifest = jdbcTemplate.queryForObject(
                "SELECT source_manifest_json FROM ai_context_snapshot WHERE generation_id = ?",
                String.class, Long.parseLong(generationId));
        assertThat(manifest).isNotBlank().doesNotContain("张心内");

        // 4. G-03 取消未完成任务：构造一条 QUEUED 任务并取消
        long cancelGenId = 9800001L + (System.nanoTime() % 100000);
        Long tplId = templateIds.get(0);
        jdbcTemplate.update(
                "INSERT INTO emr_ai_generation (id, generation_no, encounter_id, template_id, record_type, requested_by, status, progress_stage, progress_percent, version) " +
                        "VALUES (?, ?, ?, ?, 'ADMISSION', 3001, 'QUEUED', 'CONTEXT', 10, 0)",
                cancelGenId, "GEN-CANCEL-" + cancelGenId, Long.parseLong(encounterId), tplId);

        mockMvc.perform(post("/api/inpatient/v1/ai/emr-generations/" + cancelGenId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g03-cancel-" + cancelGenId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0, \"comment\": \"改为手工书写\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));
    }

    @Test
    @DisplayName("G-04~G-08：医生意图解析并仅执行勾选动作（医嘱仅落 DRAFT）、拒绝意图、AI 医嘱安全预审不改原医嘱状态")
    void doctorIntentConfirmRejectAndOrderPreReview() throws Exception {
        // 患者 10005：青霉素 SEVERE 过敏
        AdmittedContext admitted = createEncounter("10005", "G04");
        String encounterId = admitted.encounterId();
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(admitted.wardId()));

        // 1. G-04 解析医生意图（同时含医嘱草案与路径/查询意图）
        MvcResult parseRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/ai/intents")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g04-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "utterance": "请按急性冠脉综合征临床路径收治，并开立0.9%氯化钠注射液临时医嘱与起草入院记录"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PARSED")))
                .andExpect(jsonPath("$.data.actions.length()", greaterThanOrEqualTo(2)))
                .andReturn();
        JsonNode intent = objectMapper.readTree(parseRes.getResponse().getContentAsString()).path("data");
        String intentId = intent.path("intentId").asText();

        // G-05 查询意图状态
        mockMvc.perform(get("/api/inpatient/v1/ai/intents/" + intentId)
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PARSED")));

        // 找到 CREATE_ORDER_DRAFT 动作，仅勾选它执行
        String orderActionId = null;
        for (JsonNode act : intent.path("actions")) {
            if ("CREATE_ORDER_DRAFT".equals(act.path("type").asText())) {
                orderActionId = act.path("actionId").asText();
                break;
            }
        }
        assertThat(orderActionId).as("意图解析应产出 CREATE_ORDER_DRAFT 候选动作").isNotBlank();

        // 2. G-06 确认仅执行勾选的 CREATE_ORDER_DRAFT 动作 -> 医嘱仅落 DRAFT 草稿，未勾选路径不生成
        mockMvc.perform(post("/api/inpatient/v1/ai/intents/" + intentId + "/confirm")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g06-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"selectedActionIds\": [\"" + orderActionId + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("EXECUTED")));

        Integer draftOrders = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_order WHERE encounter_id = ? AND status = 'DRAFT' AND related_intent_id = ?",
                Integer.class, Long.parseLong(encounterId), Long.parseLong(intentId));
        Integer activeOrders = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_order WHERE encounter_id = ? AND status = 'ACTIVE'",
                Integer.class, Long.parseLong(encounterId));
        Integer pathways = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM patient_pathway WHERE encounter_id = ?",
                Integer.class, Long.parseLong(encounterId));
        assertThat(draftOrders).isEqualTo(1);
        assertThat(activeOrders).isZero();
        assertThat(pathways).isZero();

        // 3. G-07 拒绝意图
        MvcResult parse2Res = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/ai/intents")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g04-rej-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"utterance\": \"准备办理出院并开立出院带药\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String intent2Id = objectMapper.readTree(parse2Res.getResponse().getContentAsString()).path("data").path("intentId").asText();

        mockMvc.perform(post("/api/inpatient/v1/ai/intents/" + intent2Id + "/reject")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g07-rej-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"病情未稳定暂不执行\", \"version\": 0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("REJECTED")));

        // 4. G-08 AI 医嘱安全预审：对青霉素过敏患者开立含青霉素草稿 -> 返回高风险建议，且不改原医嘱 DRAFT 状态
        MvcResult ordRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g08-ord-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "STAT",
                                  "startTime": "2026-12-20T02:00:00Z",
                                  "source": "MANUAL",
                                  "dryRun": false,
                                  "items": [
                                    {
                                      "itemType": "DRUG",
                                      "itemCode": "DRUG-PEN-01",
                                      "itemName": "注射用青霉素钠",
                                      "quantity": 1.000,
                                      "unit": "支",
                                      "unitPrice": 15.00,
                                      "dosage": "80万U",
                                      "frequencyCode": "STAT",
                                      "routeCode": "IVGTT",
                                      "highRisk": true,
                                      "skinTestRequired": true
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(ordRes.getResponse().getContentAsString()).path("data").path("orderId").asText();

        MvcResult reviewRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/ai/order-pre-reviews")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-g08-rev-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderId": "%s",
                                  "focus": "过敏与皮试风险核查"
                                }
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recommendationId", notNullValue()))
                .andExpect(jsonPath("$.data.orderId", is(orderId)))
                .andExpect(jsonPath("$.data.recommendationType", is("ORDER_PRE_REVIEW")))
                .andExpect(jsonPath("$.data.explanation", notNullValue()))
                .andReturn();
        String reviewBody = reviewRes.getResponse().getContentAsString();
        assertThat(reviewBody).contains("青霉素");

        // 严禁改变原医嘱状态
        String orderStatusAfterPreReview = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_order WHERE id = ?", String.class, Long.parseLong(orderId));
        assertThat(orderStatusAfterPreReview).isEqualTo("DRAFT");
    }
}
