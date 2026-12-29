package com.carelink.inpatient.application.safety;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubNotificationPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T6A 模块 L 回归：超时升级与隐私安全通知、SBAR 过敏史 UNKNOWN/查档失败显式标注与 AI 空输出降级。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ClinicalSafetyRegressionTest {

    private static final AtomicLong SEQ = new AtomicLong(820_000_000L);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private CriticalValueService criticalValueService;
    @SpyBean private StubNotificationPort notificationPort;
    @SpyBean private StubStaffPort staffPort;
    @SpyBean private AiPort aiPort;

    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> alertIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        Mockito.reset(notificationPort, staffPort, aiPort);
        for (Long alertId : alertIds) {
            jdbcTemplate.update("DELETE FROM critical_value_alert WHERE id = ?", alertId);
        }
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM critical_value_alert WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encounterId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        alertIds.clear();
        encounterIds.clear();
        wardIds.clear();
    }

    @Test
    @DisplayName("L-02 危急值处置重试只生成一份病程草稿，同键不能改写处置意见")
    void ackReplayDoesNotDuplicateClinicalDraft() throws Exception {
        String tag = tag();
        String ward = "WR" + tag;
        long wardId = insertWard(ward);
        long encounter = insertEncounter(wardId, 10001, "IPR" + tag, "STABLE", 3001L, 3003L);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        long alert = insertAlert(encounter, "IPR" + tag, "CVR" + tag, "A201-01", "血清钾", "6.8 mmol/L",
                now.minusMinutes(5), now.plusMinutes(20), "UNACKED", 0, null);
        String resident = "Bearer " + jwtTokenService.issueToken(new AuthenticatedActor(
                "2001", "resident", Set.of(RoleCode.RESIDENT), Set.of(ward), "1001", "JWT"), Duration.ofMinutes(10));
        String url = "/api/inpatient/v1/critical-values/" + alert + "/ack";
        String key = "ack-replay-" + tag;
        String body = "{\"actionNote\":\"已安排复查\",\"version\":0}";
        MvcResult first = mockMvc.perform(post(url).header("Authorization", resident)
                        .header("Idempotency-Key", key).contentType("application/json").content(body))
                .andExpect(status().isOk()).andReturn();
        String record = objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("linkedEmrRecordId").asText();
        mockMvc.perform(post(url).header("Authorization", resident)
                        .header("Idempotency-Key", key).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.linkedEmrRecordId", is(record)));
        mockMvc.perform(post(url).header("Authorization", resident)
                        .header("Idempotency-Key", key).contentType("application/json")
                        .content("{\"actionNote\":\"更改处置意见\",\"version\":0}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code", is(50008)));
        assertThat(jdbcTemplate.queryForList("""
                SELECT id FROM emr_record WHERE encounter_id = ? AND creation_source = 'CRITICAL_VALUE'
                """, Long.class, encounter)).containsExactly(Long.parseLong(record));
        assertThat(jdbcTemplate.queryForObject("SELECT action_note FROM critical_value_alert WHERE id = ?",
                String.class, alert)).isEqualTo("已安排复查");
    }

    @Test
    @DisplayName("escalateOverdue：超时未签收置 escalated=1，仅通知责任/主治账号且参数不含病历原文，通知失败不回滚")
    void escalateOverdueMarksEscalatedAndSendsPrivacySafeNotification() throws Exception {
        String tag = tag();
        long wardId = insertWard("WE" + tag);
        long encounterId = insertEncounter(wardId, 10001, "IPE" + tag, "STABLE", 3001L, 3003L);
        String alertNo = "CVE" + tag;
        long alertId = insertAlert(encounterId, "IPE" + tag, alertNo, "E201-01", "血清钾", "6.8 mmol/L",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(45),
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(15),
                "UNACKED", 0, null);
        Mockito.clearInvocations(notificationPort);

        int escalated = criticalValueService.escalateOverdue(Long.toString(wardId));
        assertThat(escalated).isEqualTo(1);
        Map<String, Object> alert = jdbcTemplate.queryForMap(
                "SELECT status, escalated, version FROM critical_value_alert WHERE id = ?", alertId);
        assertThat(alert.get("status")).isEqualTo("UNACKED");
        assertThat(((Number) alert.get("escalated")).intValue()).isEqualTo(1);
        assertThat(((Number) alert.get("version")).intValue()).isEqualTo(1);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> usersCaptor = ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(notificationPort, times(1)).sendBatch(
                usersCaptor.capture(),
                eq(NotificationPort.TEMPLATE_NURSING_TASK),
                paramsCaptor.capture(),
                eq("CRITICAL_VALUE_ALERT"),
                eq(Long.toString(alertId)),
                anyString()
        );
        assertThat(usersCaptor.getValue()).containsExactlyInAnyOrder("2001", "2003");
        Map<String, String> params = paramsCaptor.getValue();
        assertThat(params.keySet()).containsExactlyInAnyOrder("alertNo", "bedCode", "itemName", "eventType");
        assertThat(params.get("alertNo")).isEqualTo(alertNo);
        assertThat(params.get("bedCode")).isEqualTo("E201-01");
        assertThat(params.get("itemName")).isEqualTo("血清钾");
        assertThat(params.get("eventType")).isEqualTo("CRITICAL_VALUE_ESCALATION");
        assertThat(params.toString()).doesNotContain("6.8 mmol/L").doesNotContain("张心内");

        assertThat(criticalValueService.escalateOverdue(Long.toString(wardId))).isZero();
        verify(notificationPort, times(1)).sendBatch(any(), anyString(), anyMap(), anyString(), anyString(), anyString());

        // 通知失败容错：异常被吞掉，升级状态保留
        String alertNo2 = "CVF" + tag;
        long alertId2 = insertAlert(encounterId, "IPE" + tag, alertNo2, "E201-02", "血钾", "6.9 mmol/L",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30),
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5),
                "UNACKED", 0, null);
        doThrow(new RuntimeException("通知服务超时"))
                .when(notificationPort).sendBatch(any(), anyString(), anyMap(), anyString(), anyString(), anyString());
        assertThat(criticalValueService.escalateOverdue(Long.toString(wardId))).isEqualTo(1);
        Integer escalatedSecond = jdbcTemplate.queryForObject(
                "SELECT escalated FROM critical_value_alert WHERE id = ?", Integer.class, alertId2);
        assertThat(escalatedSecond).isEqualTo(1);
    }

    @Test
    @DisplayName("L-03：过敏史 UNKNOWN 标注未知、查档失败标注未获取，均不冒充无过敏；AI 空输出走确定性降级")
    void handoverMarksUnknownAndUnavailableAllergyExplicitly() throws Exception {
        String tag = tag();
        long wardId = insertWard("WH" + tag);
        String wardCode = jdbcTemplate.queryForObject(
                "SELECT ward_code FROM ward WHERE id = ?", String.class, wardId);
        long unknownEncounter = insertEncounter(wardId, 10002, "IPU" + tag, "STABLE", 3001L, 3003L);
        long failedEncounter = insertEncounter(wardId, 10004, "IPF" + tag, "SERIOUS", 3001L, 3003L);
        long normalEncounter = insertEncounter(wardId, 10001, "IPN" + tag, "STABLE", 3001L, 3003L);
        insertAlert(unknownEncounter, "IPU" + tag, "CVH" + tag, "H301-01", "血清钾", "6.8 mmol/L",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30),
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(30),
                "ACKED", 0, "已处理");
        insertTask(wardId, unknownEncounter, "白班待办", "DAY", "2026-12-21 02:00:00");
        insertTask(wardId, unknownEncounter, "夜班待办", "EVENING", "2026-12-21 10:00:00");

        String token = "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("2011", "nurse", Set.of(RoleCode.NURSE), Set.of(wardCode),
                        "1001", "JWT"),
                Duration.ofMinutes(30)
        );
        MvcResult result = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/handover-report")
                        .param("shiftCode", "DAY")
                        .param("date", "2026-12-21")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("wardId").asText()).isEqualTo(Long.toString(wardId));
        assertThat(data.path("shiftCode").asText()).isEqualTo("DAY");
        assertThat(data.path("patientCount").asInt()).isEqualTo(3);
        assertThat(data.path("criticalCount").asInt()).isGreaterThanOrEqualTo(2);
        Map<String, JsonNode> items = new HashMap<>();
        data.path("items").forEach(node -> items.put(node.path("encounterId").asText(), node));

        JsonNode unknown = items.get(Long.toString(unknownEncounter));
        assertThat(unknown).isNotNull();
        assertThat(unknown.path("situation").asText()).contains("过敏史未知");
        assertThat(unknown.path("highRiskFlags").toString()).contains("过敏史未知");
        assertThat(unknown.path("recommendation").asText()).contains("核实过敏史");
        assertThat(unknown.path("recommendation").asText()).doesNotContain("无已知过敏");
        assertThat(unknown.path("alerts").toString()).contains("血清钾");
        assertThat(unknown.path("pendingTasks").toString()).contains("白班待办").doesNotContain("夜班待办");

        JsonNode failed = items.get(Long.toString(failedEncounter));
        assertThat(failed).isNotNull();
        assertThat(failed.path("situation").asText()).contains("过敏史未获取");
        assertThat(failed.path("highRiskFlags").toString()).contains("过敏史未获取");
        assertThat(failed.path("recommendation").asText()).contains("核实过敏史");
        assertThat(failed.path("recommendation").asText()).doesNotContain("无已知过敏");

        JsonNode normal = items.get(Long.toString(normalEncounter));
        assertThat(normal).isNotNull();
        assertThat(normal.path("situation").asText()).contains("无已知过敏");
        assertThat(normal.path("highRiskFlags").toString()).doesNotContain("过敏史");
        assertThat(normal.path("recommendation").asText()).isNotBlank();

        String outsider = "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("2011", "nurse", Set.of(RoleCode.NURSE), Set.of("W_OTHER"),
                        "1001", "JWT"),
                Duration.ofMinutes(30)
        );
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/handover-report")
                        .header("Authorization", outsider))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/critical-values")
                        .header("Authorization", outsider))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("L-03：AI 未知 encounterId/非文本建议不覆盖患者，顶层 summary 不扩散到所有患者")
    void handoverIgnoresUnknownEncounterNonTextAndGlobalSummary() throws Exception {
        String tag = tag();
        long wardId = insertWard("WI" + tag);
        String wardCode = jdbcTemplate.queryForObject(
                "SELECT ward_code FROM ward WHERE id = ?", String.class, wardId);
        long normalEncounter = insertEncounter(wardId, 10001, "IPI" + tag, "STABLE", 3001L, 3003L);
        long unknownAllergyEncounter = insertEncounter(wardId, 10002, "IPJ" + tag, "STABLE", 3001L, 3003L);
        String nurse = "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("2011", "nurse", Set.of(RoleCode.NURSE), Set.of(wardCode),
                        "1001", "JWT"),
                Duration.ofMinutes(30)
        );

        ObjectNode output = objectMapper.createObjectNode();
        ArrayNode aiItems = output.putArray("items");
        aiItems.addObject().put("encounterId", "999999999").put("recommendation", "未知患者建议");
        aiItems.addObject().put("recommendation", "缺失患者ID建议");
        ObjectNode nonText = aiItems.addObject();
        nonText.put("encounterId", Long.toString(unknownAllergyEncounter));
        nonText.putObject("recommendation").put("value", "对象建议");
        ObjectNode numeric = aiItems.addObject();
        numeric.put("encounterId", Long.toString(normalEncounter));
        numeric.put("recommendation", 12345);
        ObjectNode valid = aiItems.addObject();
        valid.put("encounterId", Long.toString(normalEncounter));
        valid.put("recommendation", "AI个体化建议A");
        output.put("summary", "全局摘要不应扩散");
        Mockito.doReturn(new AiStructuredResponse("req-ai-strict", "stub", "1", output))
                .when(aiPort).structured(any());

        MvcResult result = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/handover-report")
                        .param("shiftCode", "DAY")
                        .param("date", "2026-12-21")
                        .header("Authorization", nurse))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, JsonNode> items = handoverItems(result);
        JsonNode normal = items.get(Long.toString(normalEncounter));
        JsonNode allergyUnknown = items.get(Long.toString(unknownAllergyEncounter));
        assertThat(normal.path("recommendation").asText()).isEqualTo("AI个体化建议A");
        assertThat(allergyUnknown.path("recommendation").asText()).contains("核实过敏史");
        assertThat(allergyUnknown.path("recommendation").asText())
                .doesNotContain("对象建议")
                .doesNotContain("未知患者建议")
                .doesNotContain("全局摘要不应扩散")
                .doesNotContain("12345");

        ObjectNode summaryOnly = objectMapper.createObjectNode();
        summaryOnly.put("summary", "全局摘要不应扩散");
        Mockito.doReturn(new AiStructuredResponse("req-ai-summary", "stub", "1", summaryOnly))
                .when(aiPort).structured(any());
        MvcResult second = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/handover-report")
                        .param("shiftCode", "DAY")
                        .param("date", "2026-12-21")
                        .header("Authorization", nurse))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, JsonNode> secondItems = handoverItems(second);
        String normalFallback = secondItems.get(Long.toString(normalEncounter)).path("recommendation").asText();
        String allergyFallback = secondItems.get(Long.toString(unknownAllergyEncounter)).path("recommendation").asText();
        assertThat(normalFallback).doesNotContain("全局摘要不应扩散").isNotBlank();
        assertThat(allergyFallback).contains("核实过敏史").doesNotContain("全局摘要不应扩散");
        assertThat(normalFallback).isNotEqualTo(allergyFallback);
    }

    @Test
    @DisplayName("L-02：超大 version 与预检查后病区变更（TOCTOU）均被拒绝且不生成病程草稿")
    void ackRejectsOversizedVersionAndWardChangeRace() throws Exception {
        String tag = tag();
        long wardId = insertWard("WV" + tag);
        long otherWardId = insertWard("WO" + tag);
        String wardCode = jdbcTemplate.queryForObject(
                "SELECT ward_code FROM ward WHERE id = ?", String.class, wardId);
        long encounterId = insertEncounter(wardId, 10001, "IPV" + tag, "STABLE", 3001L, 3003L);
        long alertId = insertAlert(encounterId, "IPV" + tag, "CVV" + tag, "V201-01", "血清钾", "6.8 mmol/L",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(10),
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(20),
                "UNACKED", 0, null);
        String resident = "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("2001", "resident", Set.of(RoleCode.RESIDENT), Set.of(wardCode),
                        "1001", "JWT"),
                Duration.ofMinutes(30)
        );
        mockMvc.perform(post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-oversize-" + tag)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"超大版本不可签收\",\"version\":4294967296}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM critical_value_alert WHERE id = ?", String.class, alertId)).isEqualTo("UNACKED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_record WHERE encounter_id = ?", Long.class, encounterId)).isZero();

        // 预检查通过后、进入事务加锁前，患者在另一个事务中转科到病区 2
        doAnswer(invocation -> {
            jdbcTemplate.update("UPDATE inpatient_encounter SET ward_id = ? WHERE id = ?", otherWardId, encounterId);
            return invocation.callRealMethod();
        }).when(staffPort).getDoctorByUser("2001");
        mockMvc.perform(post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-toctou-" + tag)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"转科竞态签收\",\"version\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        Map<String, Object> alert = jdbcTemplate.queryForMap(
                "SELECT status, version, linked_emr_record_id FROM critical_value_alert WHERE id = ?", alertId);
        assertThat(alert.get("status")).isEqualTo("UNACKED");
        assertThat(((Number) alert.get("version")).intValue()).isZero();
        assertThat(alert.get("linked_emr_record_id")).isNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_record WHERE encounter_id = ?", Long.class, encounterId)).isZero();
    }

    @Test
    @DisplayName("L-02：医生签收生成 CRITICAL_VALUE 来源的 DAILY_COURSE 草稿版本，哈希为真实 SHA-256 且回填 linkedEmrRecordId")
    void ackWritesCriticalValueDraftCourseAndContentHash() throws Exception {
        String tag = tag();
        long wardId = insertWard("WA" + tag);
        String wardCode = jdbcTemplate.queryForObject(
                "SELECT ward_code FROM ward WHERE id = ?", String.class, wardId);
        long encounterId = insertEncounter(wardId, 10001, "IPA" + tag, "STABLE", 3001L, 3003L);
        long alertId = insertAlert(encounterId, "IPA" + tag, "CVA" + tag, "A201-01", "血清钾", "6.8 mmol/L",
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(10),
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(20),
                "UNACKED", 0, null);
        String resident = "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("2001", "resident", Set.of(RoleCode.RESIDENT), Set.of(wardCode),
                        "1001", "JWT"),
                Duration.ofMinutes(30)
        );
        MvcResult result = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/inpatient/v1/critical-values/" + alertId + "/ack")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-safety-ack-" + tag)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"actionNote\":\"已予葡萄糖酸钙静脉推注并复查电解质\",\"version\":0}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("ACKED");
        assertThat(data.path("actionNote").asText()).isEqualTo("已予葡萄糖酸钙静脉推注并复查电解质");
        long linkedRecordId = Long.parseLong(data.path("linkedEmrRecordId").asText());

        Map<String, Object> record = jdbcTemplate.queryForMap(
                "SELECT emr_category, record_type, status, review_stage, creation_source, author_doctor_id FROM emr_record WHERE id = ?",
                linkedRecordId);
        assertThat(record.get("emr_category")).isEqualTo("INPATIENT");
        assertThat(record.get("record_type")).isEqualTo("DAILY_COURSE");
        assertThat(record.get("status")).isEqualTo("DRAFT");
        assertThat(record.get("review_stage")).isEqualTo("RESIDENT_DRAFT");
        assertThat(record.get("creation_source")).isEqualTo("CRITICAL_VALUE");
        assertThat(((Number) record.get("author_doctor_id")).longValue()).isEqualTo(3001L);

        Map<String, Object> version = jdbcTemplate.queryForMap(
                "SELECT version_no, source, version_status, content_hash, CAST(content_json AS VARCHAR) AS content_text FROM emr_record_version WHERE record_id = ?",
                linkedRecordId);
        assertThat(((Number) version.get("version_no")).intValue()).isEqualTo(1);
        assertThat(version.get("source")).isEqualTo("CRITICAL_VALUE");
        assertThat(version.get("version_status")).isEqualTo("DRAFT");
        String hash = String.valueOf(version.get("content_hash"));
        assertThat(hash).hasSize(64);
        String contentText = String.valueOf(version.get("content_text"));
        // 与 ConfigJson.read 相同：兼容 H2 把文本参数写入 JSON 列后读回为 JSON 字符串字面量。
        JsonNode rawContent = objectMapper.readTree(contentText);
        String contentJson = rawContent.isTextual()
                ? objectMapper.writeValueAsString(objectMapper.readTree(rawContent.asText()))
                : objectMapper.writeValueAsString(rawContent);
        assertThat(sha256(contentJson)).isEqualTo(hash);

        Map<String, Object> alert = jdbcTemplate.queryForMap(
                "SELECT status, handled_by, action_note, linked_emr_record_id, version FROM critical_value_alert WHERE id = ?",
                alertId);
        assertThat(alert.get("status")).isEqualTo("ACKED");
        assertThat(((Number) alert.get("handled_by")).longValue()).isEqualTo(3001L);
        assertThat(((Number) alert.get("linked_emr_record_id")).longValue()).isEqualTo(linkedRecordId);
        assertThat(((Number) alert.get("version")).intValue()).isEqualTo(1);
    }

    private static String sha256(String text) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(digest);
    }

    private Map<String, JsonNode> handoverItems(MvcResult result) throws Exception {
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        Map<String, JsonNode> items = new HashMap<>();
        data.path("items").forEach(node -> items.put(node.path("encounterId").asText(), node));
        return items;
    }

    private void insertTask(
            long wardId,
            long encounterId,
            String title,
            String shiftCode,
            String plannedAt
    ) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO execution_task (id, plan_id, encounter_id, ward_id, task_type, title, shift_code, planned_at, status, high_risk, points, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, 'NURSING_CARE', ?, ?, ?, 'PENDING', 0, 1.00, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, id, encounterId, wardId, title, shiftCode,
                java.sql.Timestamp.valueOf(plannedAt));
    }

    private long insertWard(String wardCode) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, wardCode, "安全回归病区" + wardCode);
        wardIds.add(id);
        return id;
    }

    private long insertEncounter(
            long wardId,
            long patientId,
            String inpatientNo,
            String severity,
            Long residentDoctorId,
            Long attendingDoctorId
    ) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO inpatient_encounter (id, inpatient_no, application_id, patient_id, admitting_department_id, ward_id, resident_doctor_id, attending_doctor_id, status, admission_type, severity, admission_time, created_at, updated_at, version)
                VALUES (?, ?, 1, ?, 1001, ?, ?, ?, 'IN_HOSPITAL', 'ELECTIVE', ?, TIMESTAMP '2026-12-21 00:00:00', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, inpatientNo, patientId, wardId, residentDoctorId, attendingDoctorId, severity);
        encounterIds.add(id);
        return id;
    }

    private long insertAlert(
            long encounterId,
            String inpatientNo,
            String alertNo,
            String bedNo,
            String itemName,
            String valueText,
            LocalDateTime reportedAt,
            LocalDateTime deadlineAt,
            String status,
            int escalated,
            String actionNote
    ) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO critical_value_alert (id, alert_no, encounter_id, inpatient_no, bed_no, source_type, item_name, value_text, ref_range, reported_at, deadline_at, status, escalated, action_note, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, 'LIS', ?, ?, '3.5-5.5 mmol/L', ?, ?, ?, ?, ?, ?, ?, 0)
                """, id, alertNo, encounterId, inpatientNo, bedNo, itemName, valueText,
                java.sql.Timestamp.valueOf(reportedAt), java.sql.Timestamp.valueOf(deadlineAt),
                status, escalated, actionNote,
                java.sql.Timestamp.valueOf(reportedAt), java.sql.Timestamp.valueOf(reportedAt));
        alertIds.add(id);
        return id;
    }

    private static String tag() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
