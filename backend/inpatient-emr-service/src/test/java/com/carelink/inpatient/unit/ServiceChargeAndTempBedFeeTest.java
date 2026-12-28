package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 问题 2+5 计费修复：服务推荐确认同步计费（目录价/分类/医保拆分/防重复）、
 * 任务跳过作废退费、临时加床按定价 dailyFee 计床位费（无定价回退标准价）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ServiceChargeAndTempBedFeeTest {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> appIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long appId : appIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long roomTypeId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", roomTypeId);
        }
        encounterIds.clear();
        appIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
    }

    private record Fixture(String tag, long wardId, long roomId, long encounterId,
                           String nurse, String headNurse) {
    }

    /** 在院患者（职工医保）+ 单人间房型标准价 ¥200/日病房。 */
    private Fixture fixture() {
        String tag = Long.toString(System.nanoTime(), 36);
        long wardId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy,
                                  isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, wardId, "W-SCF-" + tag, "计费修复病区" + tag);
        wardIds.add(wardId);
        long roomTypeId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO room_type (id, type_code, type_name, bed_count, daily_fee, status, sort_no,
                                       created_at, updated_at, version)
                VALUES (?, ?, '单人间', 1, 200.00, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, roomTypeId, "RT_SCF_" + tag);
        roomTypeIds.add(roomTypeId);
        long roomId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction,
                                  isolation_level, status, created_at, updated_at, version)
                VALUES (?, ?, '801', ?, 'MIXED', 'NONE', 'ACTIVE',
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, roomId, wardId, roomTypeId);
        long appId = IdWorker.getId();
        // 每夹具独立患者：V17 在院唯一键下同患者不能并存两条未出院记录。
        long patientId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_application
                    (id, apply_no, patient_id, source_type, applicant_doctor_id, applicant_department_id,
                     target_department_id, preliminary_diagnosis_name, admission_reason, status, severity,
                     created_at, updated_at, version)
                VALUES (?, ?, ?, 'INTERNAL', 2001, 1001, 1001, '2型糖尿病合并肺炎', '血糖控制不佳伴发热咳嗽',
                        'ADMITTED', 'SERIOUS', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, appId, "SCF" + tag, patientId);
        appIds.add(appId);
        long encounterId = IdWorker.getId();
        LocalDateTime admissionUtc = LocalDate.now(BUSINESS_ZONE).minusDays(2)
                .atTime(10, 0).atZone(BUSINESS_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        jdbcTemplate.update("""
                INSERT INTO inpatient_encounter
                    (id, inpatient_no, application_id, patient_id, admitting_department_id, ward_id,
                     admission_diagnosis_name, status, admission_time, severity,
                     insurance_type, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, 1001, ?, '2型糖尿病合并肺炎', 'IN_HOSPITAL', ?, 'SERIOUS',
                        'EMPLOYEE_MI', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, encounterId, "IPSCF" + tag, appId, patientId, wardId, admissionUtc);
        encounterIds.add(encounterId);
        String nurse = token("2011", RoleCode.NURSE, wardId);
        String headNurse = token("2010", RoleCode.HEAD_NURSE, wardId);
        return new Fixture(tag, wardId, roomId, encounterId, nurse, headNurse);
    }

    @Test
    @DisplayName("问题2：确认生成任务同步计费（生命体征监测¥20/治疗类/职工医保拆分）；重复确认不重复收费")
    void confirmCreatesServiceChargesIdempotently() throws Exception {
        Fixture f = fixture();
        String recommendationId = recommend(f);
        String body = """
                {"recommendationId":"%s","items":[
                  {"serviceCode":"VITAL_SIGNS_MONITORING","frequency":"每4小时1次"},
                  {"serviceCode":"GLUCOSE_MONITORING","frequency":"每日4次"}]}
                """.formatted(recommendationId);
        MvcResult confirmed = confirm(f, "idem-scf-confirm-" + f.tag(), body);
        assertThat(confirmed.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(confirmed.getResponse().getContentAsString()).path("data");
        assertThat(data.path("createdCount").asInt()).isEqualTo(2);

        // 两条费用行：目录价、来源任务、分类与医保拆分同步落库。
        assertThat(serviceChargeCount(f)).isEqualTo(2);
        assertCharge(f, "VITAL_SIGNS_MONITORING", "20.00", "TREATMENT", "4.00", "16.00");
        assertCharge(f, "GLUCOSE_MONITORING", "8.00", "TREATMENT", "1.60", "6.40");
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM inpatient_charge_item
                WHERE encounter_id = ? AND source_type = 'NURSING_SERVICE'
                  AND charge_key LIKE 'SVC-TASK-%' AND status = 'UNBILLED'
                """, Integer.class, f.encounterId())).isEqualTo(2);

        // 幂等重放不重复收费；换键重复确认 409 也不重复收费。
        assertThat(confirm(f, "idem-scf-confirm-" + f.tag(), body).getResponse().getStatus())
                .isEqualTo(200);
        assertThat(serviceChargeCount(f)).isEqualTo(2);
        assertThat(confirm(f, "idem-scf-confirm2-" + f.tag(), body).getResponse().getStatus())
                .isEqualTo(409);
        assertThat(serviceChargeCount(f)).isEqualTo(2);
    }

    @Test
    @DisplayName("问题2：服务任务跳过后费用作废退费（不删行、汇总不计），未跳过服务保留")
    void skippedServiceTaskVoidsCharge() throws Exception {
        Fixture f = fixture();
        String recommendationId = recommend(f);
        String body = """
                {"recommendationId":"%s","items":[
                  {"serviceCode":"VITAL_SIGNS_MONITORING","frequency":"每4小时1次"},
                  {"serviceCode":"GLUCOSE_MONITORING","frequency":"每日4次"}]}
                """.formatted(recommendationId);
        assertThat(confirm(f, "idem-scf-skip-confirm-" + f.tag(), body).getResponse().getStatus())
                .isEqualTo(200);
        long vitalTaskId = jdbcTemplate.queryForObject("""
                SELECT id FROM execution_task WHERE encounter_id = ? AND title = '生命体征监测'
                """, Long.class, f.encounterId());

        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + vitalTaskId + "/skip")
                        .header("Authorization", f.nurse())
                        .header("Idempotency-Key", "idem-scf-skip-" + f.tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者外出检查\",\"version\":0}"))
                .andReturn();
        // 费用 GET 只读投影：跳过行在响应中投影 VOID 且保留、血糖行仍 UNBILLED，
        // 但 GET 不改账——DB 行仍 UNBILLED 且无作废原因（真退费落库在写路径）。
        MvcResult charges = mockMvc.perform(get(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/charges")
                        .header("Authorization", f.headNurse()))
                .andReturn();
        assertThat(charges.getResponse().getStatus()).isEqualTo(200);
        JsonNode chargeItems = objectMapper.readTree(charges.getResponse().getContentAsString())
                .path("data").path("items");
        JsonNode vitalItem = null;
        JsonNode glucoseItem = null;
        for (JsonNode item : chargeItems) {
            if ("VITAL_SIGNS_MONITORING".equals(item.path("itemCode").asText())) {
                vitalItem = item;
            }
            if ("GLUCOSE_MONITORING".equals(item.path("itemCode").asText())) {
                glucoseItem = item;
            }
        }
        assertThat(vitalItem).isNotNull();
        assertThat(vitalItem.path("status").asText()).isEqualTo("VOID");
        assertThat(vitalItem.path("voidReason").asText()).contains("跳过未执行");
        assertThat(glucoseItem).isNotNull();
        assertThat(glucoseItem.path("status").asText()).isEqualTo("UNBILLED");
        assertThat(chargeStatus(f, "VITAL_SIGNS_MONITORING")).isEqualTo("UNBILLED");
        assertThat(jdbcTemplate.queryForObject("""
                SELECT void_reason FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = 'VITAL_SIGNS_MONITORING'
                """, String.class, f.encounterId())).isNull();
        assertThat(serviceChargeCount(f)).isEqualTo(2);
        // 账户汇总同样只读投影，只计未作废的 ¥8，且不落库改账。
        MvcResult account = mockMvc.perform(get(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/account")
                        .header("Authorization", f.headNurse()))
                .andReturn();
        JsonNode accountData = objectMapper.readTree(account.getResponse().getContentAsString()).path("data");
        assertThat(new BigDecimal(accountData.path("occurredAmount").asText()))
                .isEqualByComparingTo("8.00");
        assertThat(chargeStatus(f, "VITAL_SIGNS_MONITORING")).isEqualTo("UNBILLED");
        // 写路径（费用生成）真退费落库：跳过行 VOID + 作废原因，不删行，血糖行保留。
        generateToday(f, "idem-scf-skip-gen-" + f.tag());
        assertThat(chargeStatus(f, "VITAL_SIGNS_MONITORING")).isEqualTo("VOID");
        assertThat(jdbcTemplate.queryForObject("""
                SELECT void_reason FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = 'VITAL_SIGNS_MONITORING'
                """, String.class, f.encounterId())).contains("跳过未执行");
        assertThat(serviceChargeCount(f)).isEqualTo(2);
        assertThat(chargeStatus(f, "GLUCOSE_MONITORING")).isEqualTo("UNBILLED");
    }

    @Test
    @DisplayName("问题5：临时加床按定价¥60/日计床位费（非单人间标准¥200）；未定价回退标准价")
    void temporaryBedChargesItsDailyFee() throws Exception {
        Fixture f = fixture();
        long tempBedId = createTempBed(f, "801-T1", "60.00");
        // 创建响应日费为临时床定价，而非房型标准价。
        assertThat(jdbcTemplate.queryForObject(
                "SELECT remark FROM bed WHERE id = ?", String.class, tempBedId))
                .contains("临时床日费¥60.00/日");
        // 床位列表（WardConfigService）日费同口径：展示定价 ¥60，不回退标准价 ¥200。
        assertThat(listedBedDailyFee(f, tempBedId)).isEqualByComparingTo("60.00");
        occupy(f, tempBedId);
        generateToday(f, "idem-scf-bed-" + f.tag());
        assertThat(bedChargeAmount(f)).isEqualByComparingTo("60.00");

        // 未定价临时床：回退所在病房房型标准价 ¥200/日。
        Fixture f2 = fixture();
        long unpricedBedId = createTempBed(f2, "801-T1", null);
        assertThat(listedBedDailyFee(f2, unpricedBedId)).isEqualByComparingTo("200.00");
        occupy(f2, unpricedBedId);
        generateToday(f2, "idem-scf-bed2-" + f2.tag());
        assertThat(bedChargeAmount(f2)).isEqualByComparingTo("200.00");
    }

    @Test
    @DisplayName("临时床同日重复生成费用：请求重试或更换幂等键均保留原账项及金额")
    void repeatedGenerationKeepsOriginalTemporaryBedCharge() throws Exception {
        Fixture f = fixture();
        long bedId = createTempBed(f, "801-T1", "73.25");
        occupy(f, bedId);
        String key = "idem-scf-repeat-" + f.tag();
        generateToday(f, key);
        String findCharge = """
                SELECT id FROM inpatient_charge_item
                WHERE encounter_id = ? AND source_type = 'BED_DAILY'
                """;
        Long originalId = jdbcTemplate.queryForObject(findCharge, Long.class, f.encounterId());
        assertThat(bedChargeAmount(f)).isEqualByComparingTo("73.25");

        // 同一请求重试与新请求重复计费分别验证接口幂等键和业务唯一键。
        for (String requestKey : List.of(key, key + "-new")) {
            generateToday(f, requestKey);
            assertThat(jdbcTemplate.queryForList(findCharge, Long.class, f.encounterId()))
                    .containsExactly(originalId);
            assertThat(bedChargeAmount(f)).isEqualByComparingTo("73.25");
        }
    }

    @Test
    @DisplayName("未定价临时床：历史备注中的旧价格不影响床位列表和实际计费")
    void copiedReasonDoesNotOverrideRoomRate() throws Exception {
        Fixture f = fixture();
        long bedId = createTempBed(f, "801-T1", null, "（临时床日费¥80.00/日）满床加床");
        assertThat(listedBedDailyFee(f, bedId)).isEqualByComparingTo("200.00");
        occupy(f, bedId);
        generateToday(f, "idem-scf-copied-" + f.tag());
        assertThat(bedChargeAmount(f)).isEqualByComparingTo("200.00");
    }

    private BigDecimal listedBedDailyFee(Fixture f, long bedId) throws Exception {
        MvcResult listed = mockMvc.perform(get(
                        "/api/inpatient/v1/wards/" + f.wardId() + "/beds")
                        .header("Authorization", f.headNurse()))
                .andReturn();
        assertThat(listed.getResponse().getStatus()).isEqualTo(200);
        JsonNode beds = objectMapper.readTree(listed.getResponse().getContentAsString()).path("data");
        for (JsonNode bed : beds) {
            if (Long.toString(bedId).equals(bed.path("bedId").asText())) {
                return new BigDecimal(bed.path("dailyFee").asText());
            }
        }
        throw new AssertionError("床位列表未找到床位 " + bedId);
    }

    private String recommend(Fixture f) throws Exception {
        MvcResult rec = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/service-recommendations")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-scf-rec-" + f.tag() + "-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andReturn();
        assertThat(rec.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(rec.getResponse().getContentAsString()).path("data");
        Set<String> codes = new HashSet<>();
        data.path("candidates").forEach(c -> codes.add(c.path("serviceCode").asText()));
        assertThat(codes).contains("VITAL_SIGNS_MONITORING", "GLUCOSE_MONITORING");
        return data.path("recommendationId").asText();
    }

    private MvcResult confirm(Fixture f, String key, String body) throws Exception {
        return mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/service-recommendations/confirm")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private long createTempBed(Fixture f, String bedCode, String dailyFee) throws Exception {
        return createTempBed(f, bedCode, dailyFee, "满床加床");
    }

    private long createTempBed(Fixture f, String bedCode, String dailyFee, String reason) throws Exception {
        String feePart = dailyFee == null ? "" : ",\"dailyFee\":" + dailyFee;
        MvcResult created = mockMvc.perform(post(
                        "/api/inpatient/v1/wards/" + f.wardId() + "/temporary-beds")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", "idem-scf-temp-" + f.tag() + "-" + bedCode)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%d","bedCode":"%s","reason":%s%s}
                                """.formatted(f.roomId(), bedCode, objectMapper.writeValueAsString(reason), feePart)))
                .andReturn();
        assertThat(created.getResponse().getStatus()).isIn(200, 201);
        JsonNode data = objectMapper.readTree(created.getResponse().getContentAsString()).path("data");
        if (dailyFee != null) {
            assertThat(new BigDecimal(data.path("dailyFee").asText()))
                    .isEqualByComparingTo(dailyFee);
        }
        return Long.parseLong(data.path("bedId").asText());
    }

    private void occupy(Fixture f, long bedId) {
        LocalDateTime startedUtc = LocalDate.now(BUSINESS_ZONE).atTime(8, 0)
                .atZone(BUSINESS_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        jdbcTemplate.update("""
                INSERT INTO bed_assignment
                    (id, encounter_id, bed_id, ward_id, room_id, assignment_type, status,
                     assigned_by, started_at, approval_level, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, 'ADD_BED', 'ACTIVE', 2010, ?, 'HEAD_NURSE',
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, IdWorker.getId(), f.encounterId(), bedId, f.wardId(), f.roomId(), startedUtc);
        jdbcTemplate.update("UPDATE inpatient_encounter SET bed_id = ? WHERE id = ?",
                bedId, f.encounterId());
        jdbcTemplate.update(
                "UPDATE bed SET status = 'OCCUPIED', current_encounter_id = ? WHERE id = ?",
                f.encounterId(), bedId);
    }

    private void generateToday(Fixture f, String key) throws Exception {
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        MvcResult result = mockMvc.perform(post(
                        "/api/inpatient/v1/encounters/" + f.encounterId() + "/charges/generate")
                        .header("Authorization", f.headNurse())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromDate":"%s","toDate":"%s","forceRecalculate":false}
                                """.formatted(today, today)))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
    }

    private int serviceChargeCount(Fixture f) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM inpatient_charge_item
                WHERE encounter_id = ? AND source_type = 'NURSING_SERVICE'
                """, Integer.class, f.encounterId());
    }

    private void assertCharge(Fixture f, String itemCode, String amount, String category,
                              String selfPay, String reimbursable) {
        assertThat(jdbcTemplate.queryForObject("""
                SELECT amount FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = ?
                """, BigDecimal.class, f.encounterId(), itemCode)).isEqualByComparingTo(amount);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT category FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = ?
                """, String.class, f.encounterId(), itemCode)).isEqualTo(category);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT self_pay_amount FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = ?
                """, BigDecimal.class, f.encounterId(), itemCode)).isEqualByComparingTo(selfPay);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT reimbursable_amount FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = ?
                """, BigDecimal.class, f.encounterId(), itemCode)).isEqualByComparingTo(reimbursable);
    }

    private String chargeStatus(Fixture f, String itemCode) {
        return jdbcTemplate.queryForObject("""
                SELECT status FROM inpatient_charge_item
                WHERE encounter_id = ? AND item_code = ?
                """, String.class, f.encounterId(), itemCode);
    }

    private BigDecimal bedChargeAmount(Fixture f) {
        return jdbcTemplate.queryForObject("""
                SELECT amount FROM inpatient_charge_item
                WHERE encounter_id = ? AND source_type = 'BED_DAILY'
                """, BigDecimal.class, f.encounterId());
    }

    private String token(String userId, RoleCode role, long wardId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role),
                        Set.of(Long.toString(wardId)), "1001", "JWT"),
                Duration.ofMinutes(30));
    }
}
