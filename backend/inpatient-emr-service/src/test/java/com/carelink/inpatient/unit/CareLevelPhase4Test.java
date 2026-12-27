package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubAiPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 4（issue #23）护理级别分期评估 + 按病情服务推荐 + 护理费按日分段。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CareLevelPhase4Test {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private StubAiPort stubAiPort;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> appIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        reset(stubAiPort);
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM care_level_assessment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long appId : appIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        encounterIds.clear();
        appIds.clear();
        wardIds.clear();
    }

    private record Fixture(String tag, long wardId, long encounterId, String nurse, String headNurse) {
    }

    /** 在院患者：入院 6 天前（住院第 7 天），诊断糖尿病合并肺炎，病情 SERIOUS，初始三级护理。 */
    private Fixture fixture() {
        String tag = Long.toString(System.nanoTime(), 36);
        long wardId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy,
                                  isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, wardId, "W-P4-" + tag, "Phase4病区" + tag);
        wardIds.add(wardId);
        long appId = IdWorker.getId();
        // V17 在院唯一键：每例唯一患者，避免同测试多 fixture 未出院撞键。
        long patientId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_application
                    (id, apply_no, patient_id, source_type, applicant_doctor_id, applicant_department_id,
                     target_department_id, preliminary_diagnosis_name, admission_reason, status, severity,
                     created_at, updated_at, version)
                VALUES (?, ?, ?, 'INTERNAL', 2001, 1001, 1001, '2型糖尿病合并肺炎', '血糖控制不佳伴发热咳嗽',
                        'ADMITTED', 'SERIOUS', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, appId, "P4" + tag, patientId);
        appIds.add(appId);
        long encounterId = IdWorker.getId();
        LocalDateTime admissionUtc = LocalDate.now(BUSINESS_ZONE).minusDays(6)
                .atTime(10, 0).atZone(BUSINESS_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        jdbcTemplate.update("""
                INSERT INTO inpatient_encounter
                    (id, inpatient_no, application_id, patient_id, admitting_department_id, ward_id,
                     care_level_id, admission_diagnosis_name, status, admission_time, severity,
                     insurance_type, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, 1001, ?, ?, '2型糖尿病合并肺炎', 'IN_HOSPITAL', ?, 'SERIOUS',
                        'EMPLOYEE_MI', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, encounterId, "IPP4" + tag, appId, patientId, wardId, careLevelId("LEVEL_3"), admissionUtc);
        encounterIds.add(encounterId);
        String nurse = token("2011", RoleCode.NURSE, Set.of(Long.toString(wardId)));
        String headNurse = token("2010", RoleCode.HEAD_NURSE, Set.of(Long.toString(wardId)));
        return new Fixture(tag, wardId, encounterId, nurse, headNurse);
    }

    /** 护理级别字典：存在则复用（演示种子口径），不存在则按种子价插入。 */
    private long careLevelId(String code) {
        List<Long> existing = jdbcTemplate.queryForList(
                "SELECT id FROM care_level WHERE level_code = ?", Long.class, code);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        long id = IdWorker.getId();
        String[] seed = switch (code) {
            case "SPECIAL" -> new String[]{"特级护理", "1", "180.00"};
            case "LEVEL_1" -> new String[]{"一级护理", "2", "80.00"};
            case "LEVEL_2" -> new String[]{"二级护理", "3", "40.00"};
            default -> new String[]{"三级护理", "4", "20.00"};
        };
        jdbcTemplate.update("""
                INSERT INTO care_level (id, level_code, level_name, level_order, daily_fee, status, sort_no,
                                        created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, code, seed[0], Integer.parseInt(seed[1]), new BigDecimal(seed[2]),
                Integer.parseInt(seed[1]));
        return id;
    }

    private MvcResult assess(Fixture f, String token, String key, long careLevelId, String stage,
                             LocalDate effectiveDate) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", token)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"careLevelId":"%d","stage":"%s","basis":"病情评估依据","effectiveDate":"%s"}
                                """.formatted(careLevelId, stage, effectiveDate)))
                .andReturn();
    }

    @Test
    @DisplayName("评估创建同步 encounter 级别；医生角色 403；他病区护士越权 403")
    void createAssessmentSyncsEncounterAndChecksPermission() throws Exception {
        Fixture f = fixture();
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        long level1 = careLevelId("LEVEL_1");
        MvcResult created = assess(f, f.nurse(), "idem-p4-assess-" + f.tag(), level1, "PROGRESSIVE", today);
        assertThat(created.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(created.getResponse().getContentAsString()).path("data");
        assertThat(data.path("careLevelId").asText()).isEqualTo(Long.toString(level1));
        assertThat(data.path("careLevelName").asText()).isEqualTo("一级护理");
        assertThat(data.path("stage").asText()).isEqualTo("PROGRESSIVE");
        assertThat(data.path("effectiveDate").asText()).isEqualTo(today.toString());
        assertThat(data.path("assessorId").asText()).isEqualTo("2011");
        assertThat(data.path("assessorName").asText()).isEqualTo("周丽娟");
        assertThat(data.path("assessedAt").asText()).isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT care_level_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(level1);

        String doctor = token("2001", RoleCode.RESIDENT, Set.of(Long.toString(f.wardId())));
        assertThat(assess(f, doctor, "idem-p4-doc-" + f.tag(), level1, "EARLY", today)
                .getResponse().getStatus()).isEqualTo(403);
        String otherWardNurse = token("2011", RoleCode.NURSE, Set.of("999999"));
        assertThat(assess(f, otherWardNurse, "idem-p4-other-" + f.tag(), level1, "EARLY", today)
                .getResponse().getStatus()).isEqualTo(403);
        // 非法分期 400
        MvcResult bad = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", f.nurse())
                        .header("Idempotency-Key", "idem-p4-bad-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"careLevelId":"%d","stage":"MIDDLE","basis":"x","effectiveDate":"%s"}
                                """.formatted(level1, today)))
                .andReturn();
        assertThat(bad.getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    @DisplayName("历史/当前/建议分期：倒序、住院天数分期建议随入院日变化、建议级别")
    void summaryHistoryCurrentAndSuggestedStage() throws Exception {
        Fixture f = fixture();
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        // 无评估：current 为 null，住院第 7 天建议 PROGRESSIVE，SERIOUS 建议一级
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", f.nurse()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.current").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.suggestedStage").value("PROGRESSIVE"))
                .andExpect(jsonPath("$.data.suggestedCareLevelId")
                        .value(Long.toString(careLevelId("LEVEL_1"))))
                .andExpect(jsonPath("$.data.history.length()").value(0));

        assess(f, f.nurse(), "idem-p4-h1-" + f.tag(), careLevelId("LEVEL_1"), "EARLY", today.minusDays(5));
        assess(f, f.headNurse(), "idem-p4-h2-" + f.tag(), careLevelId("LEVEL_2"), "PROGRESSIVE", today);
        MvcResult summary = mockMvc.perform(get(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", f.nurse()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(summary.getResponse().getContentAsString()).path("data");
        assertThat(data.path("history").size()).isEqualTo(2);
        assertThat(data.path("current").path("stage").asText()).isEqualTo("PROGRESSIVE");
        assertThat(data.path("history").get(0).path("effectiveDate").asText()).isEqualTo(today.toString());
        assertThat(data.path("history").get(1).path("effectiveDate").asText())
                .isEqualTo(today.minusDays(5).toString());
        assertThat(data.path("history").get(0).path("assessorName").asText()).isEqualTo("吴秀英");

        // 入院改到昨天 -> 第 2 天 EARLY；改到 15 天前 -> 第 16 天 LATE
        setAdmissionDaysAgo(f, 1);
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", f.nurse()))
                .andExpect(jsonPath("$.data.suggestedStage").value("EARLY"));
        setAdmissionDaysAgo(f, 15);
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", f.nurse()))
                .andExpect(jsonPath("$.data.suggestedStage").value("LATE"))
                .andExpect(jsonPath("$.data.suggestedCareLevelId")
                        .value(Long.toString(careLevelId("LEVEL_2"))));
    }

    @Test
    @DisplayName("未来生效评估待生效：不提前同步当前级别/计费，标注 pending，到期查询时生效")
    void futureAssessmentStaysPendingUntilEffectiveDate() throws Exception {
        Fixture f = fixture();
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        long level1 = careLevelId("LEVEL_1");
        long level2 = careLevelId("LEVEL_2");
        long level3 = careLevelId("LEVEL_3");
        assess(f, f.nurse(), "idem-p4-pend1-" + f.tag(), level2, "PROGRESSIVE", today);
        MvcResult future = assess(f, f.nurse(), "idem-p4-pend2-" + f.tag(), level1, "LATE",
                today.plusDays(3));
        assertThat(future.getResponse().getStatus()).isEqualTo(200);
        JsonNode created = objectMapper.readTree(future.getResponse().getContentAsString()).path("data");
        assertThat(created.path("pendingEffective").asBoolean()).isTrue();
        // 当前级别不提前变更，仍为已生效的二级
        assertThat(jdbcTemplate.queryForObject(
                "SELECT care_level_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(level2);

        MvcResult summary = mockMvc.perform(get(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", f.nurse()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(summary.getResponse().getContentAsString()).path("data");
        assertThat(data.path("current").path("careLevelId").asText()).isEqualTo(Long.toString(level2));
        assertThat(data.path("current").path("pendingEffective").asBoolean()).isFalse();
        assertThat(data.path("pending").path("careLevelId").asText()).isEqualTo(Long.toString(level1));
        assertThat(data.path("pending").path("pendingEffective").asBoolean()).isTrue();
        assertThat(data.path("pending").path("effectiveDate").asText())
                .isEqualTo(today.plusDays(3).toString());
        assertThat(data.path("history").get(0).path("pendingEffective").asBoolean()).isTrue();
        assertThat(data.path("history").get(1).path("pendingEffective").asBoolean()).isFalse();

        // 计费不提前：一级待生效期间今日护理费仍按二级 40
        generateCharges(f, "idem-p4-pend-gen-" + f.tag(), today, today, false);
        assertCareCharge(f, today, "40.00", level2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT care_level_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(level2);

        // 到期（生效日改为今天模拟到期）后评估查询同步生效
        jdbcTemplate.update(
                "UPDATE care_level_assessment SET effective_date = ? WHERE encounter_id = ? AND care_level_id = ?",
                today, f.encounterId(), level1);
        MvcResult due = mockMvc.perform(get(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/care-level-assessments")
                        .header("Authorization", f.nurse()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode dueData = objectMapper.readTree(due.getResponse().getContentAsString()).path("data");
        assertThat(dueData.path("current").path("careLevelId").asText())
                .isEqualTo(Long.toString(level1));
        assertThat(dueData.path("pending").isNull()).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT care_level_id FROM inpatient_encounter WHERE id = ?", Long.class, f.encounterId()))
                .isEqualTo(level1);

        // 只有未来评估时：current 为 null、encounter 保持入院三级、计费按三级 20
        Fixture only = fixture();
        assess(only, only.nurse(), "idem-p4-pend3-" + only.tag(), level1, "LATE", today.plusDays(2));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT care_level_id FROM inpatient_encounter WHERE id = ?", Long.class, only.encounterId()))
                .isEqualTo(level3);
        MvcResult onlySummary = mockMvc.perform(get(
                        "/api/inpatient/v1/encounters/" + only.encounterId() + "/care-level-assessments")
                        .header("Authorization", only.nurse()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode onlyData = objectMapper.readTree(onlySummary.getResponse().getContentAsString()).path("data");
        assertThat(onlyData.path("current").isNull()).isTrue();
        assertThat(onlyData.path("pending").path("careLevelId").asText())
                .isEqualTo(Long.toString(level1));
        generateCharges(only, "idem-p4-pend-gen2-" + only.tag(), today, today, false);
        assertCareCharge(only, today, "20.00", level3);
    }

    private void setAdmissionDaysAgo(Fixture f, int days) {
        LocalDateTime admissionUtc = LocalDate.now(BUSINESS_ZONE).minusDays(days)
                .atTime(10, 0).atZone(BUSINESS_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        jdbcTemplate.update("UPDATE inpatient_encounter SET admission_time = ? WHERE id = ?",
                admissionUtc, f.encounterId());
    }

    @Test
    @DisplayName("护理费按日分段：生效日前回退、跨级别分段、已提交行 force 不改、未结算 force 按新级别")
    void careFeeSplitsByAssessmentEffectiveDate() throws Exception {
        Fixture f = fixture();
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        long level1 = careLevelId("LEVEL_1");
        long level2 = careLevelId("LEVEL_2");
        long level3 = careLevelId("LEVEL_3");
        assess(f, f.nurse(), "idem-p4-fee1-" + f.tag(), level1, "EARLY", today.minusDays(2));
        assess(f, f.nurse(), "idem-p4-fee2-" + f.tag(), level2, "PROGRESSIVE", today);
        // encounter 当前级别为最新评估 LEVEL_2，无评估日回退该级别
        generateCharges(f, "idem-p4-gen-" + f.tag(), today.minusDays(3), today, false);
        assertCareCharge(f, today.minusDays(3), "40.00", level2);
        assertCareCharge(f, today.minusDays(2), "80.00", level1);
        assertCareCharge(f, today.minusDays(1), "80.00", level1);
        assertCareCharge(f, today, "40.00", level2);

        // today-2 行标记已提交；补录同生效日三级评估后 force 重算：
        // 已提交行不动，未结算的 today-1 按新级别 20，today 仍为二级 40。
        jdbcTemplate.update("""
                UPDATE inpatient_charge_item SET status = 'SUBMITTED'
                WHERE encounter_id = ? AND item_code = 'CARE' AND charge_date = ?
                """, f.encounterId(), today.minusDays(2));
        assess(f, f.nurse(), "idem-p4-fee3-" + f.tag(), level3, "PROGRESSIVE", today.minusDays(2));
        generateCharges(f, "idem-p4-gen-force-" + f.tag(), today.minusDays(3), today, true);
        assertCareCharge(f, today.minusDays(2), "80.00", level1);
        assertCareCharge(f, today.minusDays(1), "20.00", level3);
        assertCareCharge(f, today, "40.00", level2);
    }

    private void generateCharges(Fixture f, String key, LocalDate from, LocalDate to, boolean force)
            throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + f.encounterId() + "/charges/generate")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromDate":"%s","toDate":"%s","forceRecalculate":%s}
                                """.formatted(from, to, force)))
                .andExpect(status().isOk());
    }

    private void assertCareCharge(Fixture f, LocalDate day, String amount, long sourceId) {
        BigDecimal actual = jdbcTemplate.queryForObject("""
                SELECT amount FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = 'CARE' AND charge_date = ?
                """, BigDecimal.class, f.encounterId(), day);
        assertThat(actual).isEqualByComparingTo(amount);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT source_id FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = 'CARE' AND charge_date = ?
                """, Long.class, f.encounterId(), day)).isEqualTo(sourceId);
    }

    @Test
    @DisplayName("服务推荐：规则命中诊断/级别/分期、只写快照不落任务、他病区 403")
    void recommendationIsDraftOnlyWithSnapshot() throws Exception {
        Fixture f = fixture();
        assess(f, f.nurse(), "idem-p4-rec-assess-" + f.tag(),
                careLevelId("LEVEL_1"), "PROGRESSIVE", LocalDate.now(BUSINESS_ZONE));
        MvcResult result = recommend(f, f.nurse(), "idem-p4-rec-" + f.tag());
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("engine").asText()).isEqualTo("RULE");
        assertThat(data.path("recommendationId").asText()).isNotBlank();
        assertThat(data.path("generatedAt").asText()).isNotBlank();
        assertThat(data.path("expiresAt").asText()).isNotBlank();
        JsonNode glucose = candidate(data, "GLUCOSE_MONITORING");
        JsonNode nebulization = candidate(data, "NEBULIZATION");
        assertThat(glucose).isNotNull();
        assertThat(nebulization).isNotNull();
        assertThat(glucose.path("category").asText()).isEqualTo("MONITORING");
        assertThat(glucose.path("reasons").toString()).contains("糖尿病");
        assertThat(glucose.path("score").asInt()).isPositive();
        assertThat(glucose.path("suggestedFrequency").asText()).isNotBlank();
        // 不落业务库：无护理任务新增；仅 ai_recommendation 快照
        assertThat(taskCount(f)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT recommendation_type FROM ai_recommendation WHERE id = ?",
                String.class, Long.parseLong(data.path("recommendationId").asText())))
                .isEqualTo("NURSING_SERVICE");

        String otherWardNurse = token("2011", RoleCode.NURSE, Set.of("999999"));
        assertThat(recommend(f, otherWardNurse, "idem-p4-rec-other-" + f.tag())
                .getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("AI 异序重排 HYBRID 采纳顺序与理由；AI 抛错降级 RULE")
    void aiRerankHybridAndFailureDegrades() throws Exception {
        Fixture f = fixture();
        // 先取规则顺序，AI 把规则末位提前才构成异序（同序应标 RULE，见 engineLabelsSameOrderRule）
        MvcResult rule = recommend(f, f.nurse(), "idem-p4-hybrid-rule-" + f.tag());
        JsonNode ruleData = objectMapper.readTree(rule.getResponse().getContentAsString()).path("data");
        List<String> ruleCodes = new ArrayList<>();
        ruleData.path("candidates").forEach(c -> ruleCodes.add(c.path("serviceCode").asText()));
        assertThat(ruleCodes.size()).isGreaterThan(1);
        String promoted = ruleCodes.get(ruleCodes.size() - 1);
        doAnswer(invocation -> {
            ObjectNode output = objectMapper.createObjectNode();
            var candidates = output.putArray("candidates");
            ObjectNode first = candidates.addObject();
            first.put("serviceCode", promoted);
            first.put("reason", "结合病情优先安排该服务");
            ObjectNode unknown = candidates.addObject();
            unknown.put("serviceCode", "NOT_A_SERVICE");
            return new AiPort.AiStructuredResponse("req", "stub-model", "1", output);
        }).when(stubAiPort).structured(any());
        MvcResult hybrid = recommend(f, f.nurse(), "idem-p4-hybrid-" + f.tag());
        JsonNode data = objectMapper.readTree(hybrid.getResponse().getContentAsString()).path("data");
        assertThat(data.path("engine").asText()).isEqualTo("HYBRID");
        assertThat(data.path("candidates").get(0).path("serviceCode").asText())
                .isEqualTo(promoted);
        assertThat(data.path("candidates").get(0).path("reasons").toString()).contains("AI排序");
        assertThat(data.toString()).doesNotContain("NOT_A_SERVICE");

        reset(stubAiPort);
        doThrow(new IllegalStateException("ai down")).when(stubAiPort).structured(any());
        MvcResult degraded = recommend(f, f.nurse(), "idem-p4-degrade-" + f.tag());
        JsonNode degradedData = objectMapper.readTree(degraded.getResponse().getContentAsString()).path("data");
        assertThat(degradedData.path("engine").asText()).isEqualTo("RULE");
        assertThat(degradedData.path("candidates").size()).isPositive();
    }

    @Test
    @DisplayName("engine 如实标注：AI 同序标 RULE 不展示 AI 理由（与调配推荐一致）")
    void engineLabelsSameOrderRule() throws Exception {
        Fixture f = fixture();
        // 先取规则顺序（桩 AI 无候选结果 -> RULE）
        MvcResult rule = recommend(f, f.nurse(), "idem-p4-engine-rule-" + f.tag());
        JsonNode ruleData = objectMapper.readTree(rule.getResponse().getContentAsString()).path("data");
        assertThat(ruleData.path("engine").asText()).isEqualTo("RULE");
        List<String> ruleCodes = new ArrayList<>();
        ruleData.path("candidates").forEach(c -> ruleCodes.add(c.path("serviceCode").asText()));
        assertThat(ruleCodes).isNotEmpty();

        // AI 返回与规则完全相同的顺序（带理由）：如实标 RULE 且不展示 AI 理由，分数不变
        doAnswer(invocation -> {
            ObjectNode output = objectMapper.createObjectNode();
            var candidates = output.putArray("candidates");
            for (String code : ruleCodes) {
                ObjectNode item = candidates.addObject();
                item.put("serviceCode", code);
                item.put("reason", "与规则一致的排序理由");
            }
            return new AiPort.AiStructuredResponse("req", "stub-model", "1", output);
        }).when(stubAiPort).structured(any());
        MvcResult same = recommend(f, f.nurse(), "idem-p4-engine-same-" + f.tag());
        JsonNode sameData = objectMapper.readTree(same.getResponse().getContentAsString()).path("data");
        assertThat(sameData.path("engine").asText()).isEqualTo("RULE");
        List<String> sameCodes = new ArrayList<>();
        sameData.path("candidates").forEach(c -> sameCodes.add(c.path("serviceCode").asText()));
        assertThat(sameCodes).isEqualTo(ruleCodes);
        assertThat(sameData.path("candidates").toString()).doesNotContain("AI排序");
        assertThat(sameData.path("candidates").get(0).path("score").asInt())
                .isEqualTo(ruleData.path("candidates").get(0).path("score").asInt());
    }

    @Test
    @DisplayName("确认生成 PENDING 任务（plan 为空、含频次与来源）；幂等重放；重复确认 409；候选外服务 400")
    void confirmCreatesTasksIdempotently() throws Exception {
        Fixture f = fixture();
        MvcResult rec = recommend(f, f.headNurse(), "idem-p4-confirm-rec-" + f.tag());
        String recommendationId = objectMapper.readTree(rec.getResponse().getContentAsString())
                .path("data").path("recommendationId").asText();
        String body = """
                {"recommendationId":"%s","items":[
                  {"serviceCode":"GLUCOSE_MONITORING","frequency":"每日4次"},
                  {"serviceCode":"NEBULIZATION","frequency":"每日2次"}]}
                """.formatted(recommendationId);
        MvcResult confirmed = confirm(f, f.headNurse(), "idem-p4-confirm-" + f.tag(), body);
        assertThat(confirmed.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(confirmed.getResponse().getContentAsString()).path("data");
        assertThat(data.path("createdCount").asInt()).isEqualTo(2);
        assertThat(data.path("createdTaskIds").size()).isEqualTo(2);
        assertThat(taskCount(f)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM execution_task
                WHERE encounter_id = ? AND status = 'PENDING' AND plan_id IS NULL
                """, Integer.class, f.encounterId())).isEqualTo(2);
        String description = jdbcTemplate.queryForObject("""
                SELECT description FROM execution_task WHERE encounter_id = ? AND title = '血糖监测'
                """, String.class, f.encounterId());
        assertThat(description).contains("每日4次").contains("按病情服务推荐").contains(recommendationId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ai_recommendation WHERE id = ?",
                String.class, Long.parseLong(recommendationId))).isEqualTo("ACCEPTED");

        // 幂等重放同结果不新增任务
        MvcResult replay = confirm(f, f.headNurse(), "idem-p4-confirm-" + f.tag(), body);
        JsonNode replayData = objectMapper.readTree(replay.getResponse().getContentAsString()).path("data");
        assertThat(replayData.path("createdTaskIds").toString())
                .isEqualTo(data.path("createdTaskIds").toString());
        assertThat(taskCount(f)).isEqualTo(2);
        // 换幂等键重复确认同一推荐 -> 409
        assertThat(confirm(f, f.headNurse(), "idem-p4-confirm2-" + f.tag(), body)
                .getResponse().getStatus()).isEqualTo(409);

        // 新推荐确认候选外服务 -> 400 且不生成任务
        MvcResult rec2 = recommend(f, f.headNurse(), "idem-p4-confirm-rec2-" + f.tag());
        JsonNode rec2Data = objectMapper.readTree(rec2.getResponse().getContentAsString()).path("data");
        Set<String> candidateCodes = new HashSet<>();
        rec2Data.path("candidates").forEach(c -> candidateCodes.add(c.path("serviceCode").asText()));
        String outsideCode = List.of("TURNING", "ORAL_CARE", "SPUTUM_SUCTION", "PERINEAL_CARE",
                        "REHAB_GUIDANCE", "PAIN_ASSESSMENT", "OXYGEN_THERAPY")
                .stream().filter(code -> !candidateCodes.contains(code)).findFirst().orElse("NOT_A_SERVICE");
        int tasksBefore = taskCount(f);
        MvcResult bad = confirm(f, f.headNurse(), "idem-p4-confirm-bad-" + f.tag(), """
                {"recommendationId":"%s","items":[{"serviceCode":"%s","frequency":"每日1次"}]}
                """.formatted(rec2Data.path("recommendationId").asText(), outsideCode));
        assertThat(bad.getResponse().getStatus()).isEqualTo(400);
        assertThat(taskCount(f)).isEqualTo(tasksBefore);
    }

    private MvcResult recommend(Fixture f, String token, String key) throws Exception {
        return mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/service-recommendations")
                        .header("Authorization", token)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andReturn();
    }

    private MvcResult confirm(Fixture f, String token, String key, String body) throws Exception {
        return mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/service-recommendations/confirm")
                        .header("Authorization", token)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private JsonNode candidate(JsonNode data, String serviceCode) {
        for (JsonNode candidate : data.path("candidates")) {
            if (serviceCode.equals(candidate.path("serviceCode").asText())) {
                return candidate;
            }
        }
        return null;
    }

    private int taskCount(Fixture f) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM execution_task WHERE encounter_id = ?",
                Integer.class, f.encounterId());
    }

    private String token(String userId, RoleCode role, Set<String> wardIds) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role),
                        new HashSet<>(wardIds), "1001", "JWT"),
                Duration.ofMinutes(30));
    }
}
