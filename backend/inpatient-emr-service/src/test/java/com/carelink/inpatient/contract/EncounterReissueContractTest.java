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
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T2C「重新生成住院号」规则 2 契约红灯测试（严禁 Grok 删改断言）：
 * 仅允许尚无医嘱、护理执行记录与费用项的误接收记录重发住院号（原记录置 CANCELLED + replaced_by_encounter_id + reissue_reason）；
 * 一旦存在医嘱或费用项必须硬拦截返回 409 / 50005。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EncounterReissueContractTest {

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

    private JsonNode createPreAdmission(String doctor, String headNurse, String suffix) throws Exception {
        return createPreAdmission(doctor, headNurse, suffix, "10002");
    }

    private JsonNode createPreAdmission(String doctor, String headNurse, String suffix, String patientId) throws Exception {
        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-reissue-app-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "EMERGENCY",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "重发住院号边界测试"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-reissue-sub-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-reissue-acc-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data");
    }

    @Test
    @DisplayName("无医嘱/护理执行/费用时允许重发住院号：原记录置 CANCELLED 并写 replaced_by_encounter_id，生成新 IP 号且更新申请指向")
    void reissueSucceedsWhenNoOrdersTasksOrChargesExist() throws Exception {
        String doctor = tokenFor("2001", RoleCode.RESIDENT);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);

        JsonNode acc = createPreAdmission(doctor, headNurse, "OK");
        String oldEncounterId = acc.path("encounterId").asText();
        String oldInpatientNo = acc.path("inpatientNo").asText();
        String appId = acc.path("applicationId").asText();

        // 非 HEAD_NURSE/CHIEF 拒绝 -> 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + oldEncounterId + "/reissue-inpatient-no")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-reissue-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"误接收重发\", \"version\": 0}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // HEAD_NURSE 正常重发 -> 200 返回新 Encounter
        MvcResult reissuedRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + oldEncounterId + "/reissue-inpatient-no")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-reissue-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"入院途径登记错误需重发住院号\", \"version\": 0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.encounterId", not(oldEncounterId)))
                .andExpect(jsonPath("$.data.inpatientNo", startsWith("IP")))
                .andExpect(jsonPath("$.data.inpatientNo", not(oldInpatientNo)))
                .andExpect(jsonPath("$.data.applicationId", is(appId)))
                .andExpect(jsonPath("$.data.status", is("PRE_ADMISSION")))
                .andReturn();

        String newEncounterId = objectMapper.readTree(reissuedRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        // 原记录标 CANCELLED + replaced_by_encounter_id + reissue_reason
        Map<String, Object> oldRow = jdbcTemplate.queryForMap(
                "SELECT status, replaced_by_encounter_id, reissue_reason FROM inpatient_encounter WHERE id = ?",
                Long.parseLong(oldEncounterId)
        );
        assertThat(oldRow.get("status")).isEqualTo("CANCELLED");
        assertThat(String.valueOf(oldRow.get("replaced_by_encounter_id"))).isEqualTo(newEncounterId);
        assertThat(String.valueOf(oldRow.get("reissue_reason"))).contains("重发住院号");

        // 申请单 current_encounter_id 指向新住院记录
        Long currentEncId = jdbcTemplate.queryForObject(
                "SELECT current_encounter_id FROM inpatient_application WHERE id = ?",
                Long.class, Long.parseLong(appId)
        );
        assertThat(currentEncId).isEqualTo(Long.parseLong(newEncounterId));
    }

    @Test
    @DisplayName("已有医嘱或费用项时硬拦截禁止重发住院号（409 / 50005）")
    void reissueMustBeBlockedWhenOrderOrChargeExists() throws Exception {
        String doctor = tokenFor("2001", RoleCode.RESIDENT);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);

        // 场景 1：已有医嘱记录 -> 409 / 50005
        JsonNode accOrder = createPreAdmission(doctor, headNurse, "BLK-ORD");
        long encOrderId = Long.parseLong(accOrder.path("encounterId").asText());
        jdbcTemplate.update(
                "INSERT INTO inpatient_order (id, order_no, encounter_id, doctor_id, order_type, status, source) VALUES (?, ?, ?, ?, 'STAT', 'DRAFT', 'MANUAL')",
                990001L, "ORD-REISSUE-BLK-1", encOrderId, 3001L
        );

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encOrderId + "/reissue-inpatient-no")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-reissue-blk-ord")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"已有医嘱尝试重发\", \"version\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 场景 2：已有住院费用项 -> 409 / 50005
        JsonNode accCharge = createPreAdmission(doctor, headNurse, "BLK-CHG", "10001"); // 独立患者：场景1预住院未关闭，同患者会被重复收住院拦截
        long encChargeId = Long.parseLong(accCharge.path("encounterId").asText());
        jdbcTemplate.update(
                "INSERT INTO inpatient_charge_item (id, charge_key, encounter_id, source_type, item_code, item_name, quantity, unit_price, amount, charge_date, status) " +
                        "VALUES (?, ?, ?, 'BED_DAILY', 'BED-01', '床位费', 1.000, 100.00, 100.00, CURRENT_DATE, 'UNBILLED')",
                990002L, "CHG-REISSUE-BLK-1", encChargeId
        );

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encChargeId + "/reissue-inpatient-no")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-reissue-blk-chg")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"已有费用尝试重发\", \"version\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }
}
