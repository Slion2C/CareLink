package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubBillingPort;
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
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * review-t5a-01 的行为回归：财务门禁、历史占床、建单窗口、付款账号与日费。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DischargeReviewFixesTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private StubBillingPort billingPort;
    @SpyBean private StaffPort staffPort;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();
    private final List<Long> careLevelIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        Mockito.reset(billingPort, staffPort);
        for (Long encId : encounterIds) {
            jdbcTemplate.update("DELETE FROM inpatient_discharge WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM emr_signature WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id IN (SELECT id FROM emr_record WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encId);
        }
        for (Long appId : applicationIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long rtId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", rtId);
        }
        for (Long clId : careLevelIds) {
            jdbcTemplate.update("DELETE FROM care_level WHERE id = ?", clId);
        }
        for (Long tplId : templateIds) {
            jdbcTemplate.update("DELETE FROM emr_template WHERE id = ?", tplId);
        }
        encounterIds.clear();
        applicationIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
        careLevelIds.clear();
        templateIds.clear();
    }

    @Test
    @DisplayName("BLOCKER-2：非零结算没有缴费单号时拒绝完成出院")
    void nonZeroSettlementWithoutPayOrderRejectsCompletion() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String dischargeId = initiate(ctx, resident, tag);
        jdbcTemplate.update("""
                UPDATE inpatient_discharge
                   SET settlement_no = 'SETBLOCK', settlement_amount = 200.00,
                       settlement_status = 'SETTLING', status = 'SETTLEMENT_PENDING', pay_order_no = NULL
                 WHERE id = ?
                """, Long.parseLong(dischargeId));
        insertCharge(ctx.encounterId(), "SUBMITTED", "SETBLOCK", "200.00");

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-b2-pos-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("缴费单号")));
        assertThat(encounterStatus(ctx.encounterId())).isEqualTo("PENDING_DISCHARGE"); // D-11 发起后待出院
        verify(billingPort, never()).queryPayOrder(anyString());
    }

    @Test
    @DisplayName("BLOCKER-2：零费用出院仍有已提交费用时拒绝完成")
    void zeroFeeWithDirtySubmittedChargeRejectsCompletion() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String dischargeId = initiate(ctx, resident, tag);
        submitPayer(ctx, resident, tag, "88001", "idem-b2-zero-" + tag);
        insertCharge(ctx.encounterId(), "SUBMITTED", "DIRTY", "10.00");
        signSummary(ctx, tag);

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-b2-dirty-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("已提交")));
        assertThat(encounterStatus(ctx.encounterId())).isEqualTo("PENDING_DISCHARGE"); // D-11 发起后待出院
        assertThat(countCharges(ctx.encounterId(), "SUBMITTED")).isEqualTo(1L);
    }

    @Test
    @DisplayName("BLOCKER-3：退款未成功、金额不符或空结果时保持 REFUND_PENDING 并阻断出院")
    void refundViewMustSucceedBeforeFinalize() throws Exception {
        rejectRefund(new BillingPort.RefundView(
                "RF-FAIL", "placeholder", new BigDecimal("1.00"), OffsetDateTime.now(ZoneOffset.UTC), "FAILED"));
        rejectRefund(new BillingPort.RefundView(
                "RF-AMT", "placeholder", new BigDecimal("1.00"), OffsetDateTime.now(ZoneOffset.UTC), "SUCCESS"));
        rejectRefund(null);
    }

    @Test
    @DisplayName("MAJOR-2：完成出院不改写转床留下的历史 RELEASED 占床")
    void historicalReleasedAssignmentIsNotRewritten() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        long encId = Long.parseLong(ctx.encounterId());
        Map<String, Object> active = jdbcTemplate.queryForMap(
                "SELECT id, bed_id, ward_id, room_id, assigned_by FROM bed_assignment WHERE encounter_id = ? AND status = 'ACTIVE'",
                encId);
        long historicalId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO bed_assignment (
                    id, encounter_id, bed_id, ward_id, room_id, assignment_type, status, assigned_by,
                    started_at, ended_at, ended_by, approval_level, created_by, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, 'TRANSFER', 'RELEASED', ?,
                        TIMESTAMP '2026-12-01 00:00:00', TIMESTAMP '2026-12-02 08:00:00', 4242, 'HEAD_NURSE',
                        2010, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """,
                historicalId, encId, asLong(col(active, "bed_id")), asLong(col(active, "ward_id")),
                asLong(col(active, "room_id")), asLong(col(active, "assigned_by")));
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String headNurse = token("2010", RoleCode.HEAD_NURSE, ctx.wardCode());
        String dischargeId = initiate(ctx, resident, tag);
        submitPayer(ctx, resident, tag, "88001", "idem-m2-sub-" + tag);
        signSummary(ctx, tag);

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-m2-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("COMPLETED")));

        assertThat(text(historicalId, "status")).isEqualTo("RELEASED");
        assertThat(text(historicalId, "ended_by")).isEqualTo("4242");
        assertThat(instantText(historicalId)).startsWith("2026-12-02 08:00:00");
        Long rewritten = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ? AND status = 'RELEASED' AND ended_by = 4242",
                Long.class, encId);
        assertThat(rewritten).isEqualTo(1L);
        Long currentReleased = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ? AND id <> ? AND status = 'RELEASED' AND ended_by = 2010",
                Long.class, encId, historicalId);
        assertThat(currentReleased).isEqualTo(1L);
    }

    @Test
    @DisplayName("MAJOR-3：建单处理中禁止按未付款取消，回填也不写入已取消批次")
    void settlingWithoutPayOrderRejectsCancelAndBackfill() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        insertCharge(ctx.encounterId(), "UNBILLED", null, "80.00");
        String dischargeId = initiate(ctx, resident, tag);
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m3-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isOk());
        jdbcTemplate.update("""
                UPDATE inpatient_discharge
                   SET pay_order_no = NULL
                 WHERE id = ?
                """, Long.parseLong(dischargeId));
        jdbcTemplate.update("UPDATE inpatient_charge_item SET pay_order_no = NULL WHERE encounter_id = ?",
                Long.parseLong(ctx.encounterId()));
        int version = dischargeVersion(dischargeId, resident);

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m3-cancel-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"建单窗口取消\",\"version\":" + version + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("建单处理中")));
        assertThat(dischargeColumn(dischargeId, "status")).isEqualTo("SETTLEMENT_PENDING");
        assertThat(dischargeColumn(dischargeId, "pay_order_no")).isNull();

        closeEncounter(ctx);
        String tag2 = tag();
        Admitted raced = admit(tag2);
        insertCharge(raced.encounterId(), "UNBILLED", null, "80.00");
        String resident2 = token("2001", RoleCode.RESIDENT, raced.wardCode());
        initiate(raced, resident2, tag2);
        doAnswer(invocation -> {
            jdbcTemplate.update("""
                    UPDATE inpatient_discharge
                       SET status = 'CANCELLED', settlement_status = 'UNSETTLED'
                     WHERE encounter_id = ?
                    """, Long.parseLong(raced.encounterId()));
            jdbcTemplate.update("""
                    UPDATE inpatient_charge_item
                       SET status = 'UNBILLED'
                     WHERE encounter_id = ?
                    """, Long.parseLong(raced.encounterId()));
            return invocation.callRealMethod();
        }).when(billingPort).createPayOrder(any(), anyString());

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + raced.encounterId() + "/charges/submit")
                        .header("Authorization", resident2)
                        .header("Idempotency-Key", "idem-m3-race-" + tag2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(dischargeColumnByEncounter(raced.encounterId(), "pay_order_no")).isNull();
        assertThat(dischargeColumnByEncounter(raced.encounterId(), "status")).isEqualTo("CANCELLED");
        Long polluted = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND pay_order_no IS NOT NULL",
                Long.class, Long.parseLong(raced.encounterId()));
        assertThat(polluted).isZero();
    }

    @Test
    @DisplayName("MAJOR-4：前导零付款账号与跨病区请求都不调用医护目录")
    void payerCanonicalizationAndWardCheckHappenBeforeStaffLookup() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        initiate(ctx, resident, tag);
        Mockito.clearInvocations(staffPort);

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m4-zero-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"02001\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        String outsider = token("2001", RoleCode.RESIDENT, "W_OTHER");
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", outsider)
                        .header("Idempotency-Key", "idem-m4-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        verify(staffPort, never()).getDoctorByUser(anyString());
        verify(staffPort, never()).getNurseByUser(anyString());

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeIdOf(ctx.encounterId()) + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m4-reason-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + "长".repeat(501) + "\",\"version\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        assertThat(dischargeColumnByEncounter(ctx.encounterId(), "status")).isEqualTo("SUMMARY_PENDING");
    }

    @Test
    @DisplayName("MAJOR-5：转床按各日有效占床计床位费，空档日不计床位费")
    void bedFeeFollowsEachDaysAssignment() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        long encId = Long.parseLong(ctx.encounterId());
        String admin = token("9001", RoleCode.ADMIN, ctx.wardCode());
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-m5-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RTM5_%s","typeName":"单人间","bedCount":1,"dailyFee":200.00,"status":"ACTIVE","sortNo":2}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        long expensiveTypeId = Long.parseLong(objectMapper.readTree(rtRes.getResponse().getContentAsString())
                .path("data").path("roomTypeId").asText());
        roomTypeIds.add(expensiveTypeId);

        Map<String, Object> active = jdbcTemplate.queryForMap(
                "SELECT id, ward_id, assigned_by FROM bed_assignment WHERE encounter_id = ? AND status = 'ACTIVE'", encId);
        long wardId = asLong(col(active, "ward_id"));
        jdbcTemplate.update("""
                UPDATE bed_assignment
                   SET status = 'RELEASED',
                       started_at = TIMESTAMP '2026-12-19 16:00:00',
                       ended_at = TIMESTAMP '2026-12-20 16:00:00',
                       ended_by = 9001
                 WHERE id = ?
                """, asLong(col(active, "id")));
        long roomId = IdWorker.getId();
        long bedId = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, 'MIXED', 'NONE', 'ACTIVE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, roomId, wardId, "H9" + tag.substring(0, 4), expensiveTypeId);
        jdbcTemplate.update("""
                INSERT INTO bed (id, ward_id, room_id, bed_no, bed_type, status, is_added_bed, is_locked, created_at, updated_at, version)
                VALUES (?, ?, ?, 'H9-01', 'STANDARD', 'OCCUPIED', 0, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, bedId, wardId, roomId);
        jdbcTemplate.update("""
                INSERT INTO bed_assignment (
                    id, encounter_id, bed_id, ward_id, room_id, assignment_type, status, assigned_by,
                    started_at, approval_level, created_by, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, ?, 'TRANSFER', 'ACTIVE', ?, TIMESTAMP '2026-12-20 16:00:00', 'HEAD_NURSE',
                        2010, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, IdWorker.getId(), encId, bedId, wardId, roomId, asLong(col(active, "assigned_by")));

        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/generate")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m5-gen-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromDate\":\"2026-12-19\",\"toDate\":\"2026-12-21\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.generatedCount", is(5)))
                .andExpect(jsonPath("$.data.totalAmount", is(560)));

        assertThat(chargeCount(encId, "BED", "2026-12-19")).isZero();
        assertThat(chargeAmount(encId, "CARE", "2026-12-19")).isEqualByComparingTo("80.00");
        assertThat(chargeAmount(encId, "BED", "2026-12-20")).isEqualByComparingTo("120.00");
        assertThat(chargeAmount(encId, "BED", "2026-12-21")).isEqualByComparingTo("200.00");
    }

    @Test
    @DisplayName("MAJOR-6：超大数量和单价在写库前返回 400")
    void oversizedMoneyIsRejectedBeforeUpdate() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        long quantityId = insertCharge(ctx.encounterId(), "UNBILLED", null, "10.00");
        long priceId = insertCharge(ctx.encounterId(), "UNBILLED", null, "12.00");
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());

        mockMvc.perform(post("/api/inpatient/v1/charges/" + quantityId + "/adjust")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m6-qty-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":"1000000000.000","unitPrice":"1.00","amount":"1000000000.00","reason":"超数量","version":0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/charges/" + priceId + "/adjust")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m6-price-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":"1.000","unitPrice":"10000000000.00","amount":"10000000000.00","reason":"超单价","version":0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        assertThat(chargeVersion(quantityId)).isZero();
        assertThat(chargeVersion(priceId)).isZero();
    }

    @Test
    @DisplayName("MAJOR-7：缴费端口运行时异常映射为 424，并保持 REFUND_PENDING")
    void billingRuntimeExceptionStaysRefundPending() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        insertCharge(ctx.encounterId(), "UNBILLED", null, "60.00");
        String dischargeId = initiate(ctx, resident, tag);
        String payOrderNo = submitPayer(ctx, resident, tag, "88001", "idem-m7-sub-" + tag);
        billingPort.markPaid(payOrderNo);
        doThrow(new RuntimeException("连接缴费服务超时")).when(billingPort).refundPayOrder(any(), anyString());
        int version = dischargeVersion(dischargeId, resident);

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m7-cancel-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"外部超时\",\"version\":" + version + "}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        assertThat(countCharges(ctx.encounterId(), "REFUND_PENDING")).isEqualTo(1L);
        assertThat(dischargeColumn(dischargeId, "status")).isNotEqualTo("CANCELLED");

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m7-comp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("退款处理中")));
    }

    @Test
    @DisplayName("MINOR：命中幂等缓存不再调用缴费端口，重复费用编号在重放时拒绝")
    void cachedSubmitAndCompleteDoNotRepeatBillingCalls() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        long chargeId = insertCharge(ctx.encounterId(), "UNBILLED", null, "40.00");
        String dischargeId = initiate(ctx, resident, tag);
        String body = "{\"payerUserId\":\"88001\"}";
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-cache-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-cache-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
        verify(billingPort, times(1)).createPayOrder(any(), anyString());

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-cache-dup-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\",\"chargeIds\":[\"" + chargeId + "\",\"" + chargeId + "\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        verify(billingPort, times(1)).createPayOrder(any(), anyString());

        String payOrderNo = dischargeColumn(dischargeId, "pay_order_no");
        billingPort.markPaid(payOrderNo);
        signSummary(ctx, tag);
        String completeBody = "{}";
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-cache-comp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(completeBody))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-cache-comp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(completeBody))
                .andExpect(status().isOk());
        verify(billingPort, times(1)).queryPayOrder(payOrderNo);
    }

    @Test
    @DisplayName("MAJOR-2R：H-01/H-04/H-06/H-07 状态变化后同键重放返回缓存，且不再调用医护目录")
    void sameKeyReplayReturnsCacheAfterStateChange() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String initiateBody = "{\"plannedDischargeDate\":\"2026-12-21\"}";
        MvcResult initiated = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-r3-init-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initiateBody))
                .andExpect(status().isCreated())
                .andReturn();
        String dischargeId = objectMapper.readTree(initiated.getResponse().getContentAsString()).path("data").path("dischargeId").asText();

        String generateBody = "{\"fromDate\":\"2026-12-21\",\"toDate\":\"2026-12-21\"}";
        MvcResult generated = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/generate")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-r3-gen-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(generateBody))
                .andExpect(status().isOk())
                .andReturn();
        int generatedCount = objectMapper.readTree(generated.getResponse().getContentAsString()).path("data").path("generatedCount").asInt();
        long chargesBeforeReplay = countCharges(ctx.encounterId(), "UNBILLED");

        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = ?", Long.parseLong(ctx.encounterId()));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-r3-init-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initiateBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.dischargeId", is(dischargeId)))
                .andExpect(jsonPath("$.data.status", is("SUMMARY_PENDING")));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/generate")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-r3-gen-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(generateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.generatedCount", is(generatedCount)));
        assertThat(countCharges(ctx.encounterId(), "UNBILLED")).isEqualTo(chargesBeforeReplay);

        String tagPay = tag();
        Admitted paying = admit(tagPay);
        String residentPay = token("2001", RoleCode.RESIDENT, paying.wardCode());
        insertCharge(paying.encounterId(), "UNBILLED", null, "40.00");
        initiate(paying, residentPay, tagPay);
        Mockito.clearInvocations(staffPort, billingPort);
        String submitBody = "{\"payerUserId\":\"88001\"}";
        MvcResult submitted = mockMvc.perform(post("/api/inpatient/v1/encounters/" + paying.encounterId() + "/charges/submit")
                        .header("Authorization", residentPay)
                        .header("Idempotency-Key", "idem-r3-sub-" + tagPay)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submitBody))
                .andExpect(status().isOk())
                .andReturn();
        String batchNo = objectMapper.readTree(submitted.getResponse().getContentAsString()).path("data").path("batchNo").asText();
        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = ?", Long.parseLong(paying.encounterId()));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + paying.encounterId() + "/charges/submit")
                        .header("Authorization", residentPay)
                        .header("Idempotency-Key", "idem-r3-sub-" + tagPay)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(submitBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batchNo", is(batchNo)));
        verify(staffPort, times(1)).getDoctorByUser(anyString());
        verify(staffPort, times(1)).getNurseByUser(anyString());
        verify(billingPort, times(1)).createPayOrder(any(), anyString());

        String tagCancel = tag();
        Admitted cancelling = admit(tagCancel);
        String residentCancel = token("2001", RoleCode.RESIDENT, cancelling.wardCode());
        String cancelDischargeId = initiate(cancelling, residentCancel, tagCancel);
        int version = dischargeVersion(cancelDischargeId, residentCancel);
        String cancelBody = "{\"reason\":\"同键重放取消\",\"version\":" + version + "}";
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + cancelDischargeId + "/cancel")
                        .header("Authorization", residentCancel)
                        .header("Idempotency-Key", "idem-r3-cancel-" + tagCancel)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cancelBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + cancelDischargeId + "/cancel")
                        .header("Authorization", residentCancel)
                        .header("Idempotency-Key", "idem-r3-cancel-" + tagCancel)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cancelBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + cancelDischargeId + "/cancel")
                        .header("Authorization", residentCancel)
                        .header("Idempotency-Key", "idem-r3-cancel-new-" + tagCancel)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cancelBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("MINOR：费用合计超限返回 400，缴费空结果与医护目录超时返回 424")
    void batchCapAndExternalNullOrStaffTimeout() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        initiate(ctx, resident, tag);
        insertCharge(ctx.encounterId(), "UNBILLED", null, "6000000000.00");
        insertCharge(ctx.encounterId(), "UNBILLED", null, "6000000000.00");
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-r3-cap-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())))
                .andExpect(jsonPath("$.message", containsString("合计")));
        verify(billingPort, never()).createPayOrder(any(), anyString());

        closeEncounter(ctx);
        String tagNull = tag();
        Admitted missing = admit(tagNull);
        String residentNull = token("2001", RoleCode.RESIDENT, missing.wardCode());
        insertCharge(missing.encounterId(), "UNBILLED", null, "30.00");
        initiate(missing, residentNull, tagNull);
        doReturn(null).when(billingPort).createPayOrder(any(), anyString());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + missing.encounterId() + "/charges/submit")
                        .header("Authorization", residentNull)
                        .header("Idempotency-Key", "idem-r3-nullpay-" + tagNull)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        assertThat(dischargeColumnByEncounter(missing.encounterId(), "pay_order_no")).isNull();

        Mockito.reset(billingPort);
        closeEncounter(missing);
        String tagBlank = tag();
        Admitted blank = admit(tagBlank);
        String residentBlank = token("2001", RoleCode.RESIDENT, blank.wardCode());
        insertCharge(blank.encounterId(), "UNBILLED", null, "30.00");
        initiate(blank, residentBlank, tagBlank);
        doReturn(new BillingPort.PayOrderView("", BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "SET-BLANK", new BigDecimal("30.00"), "PENDING_PAYMENT"))
                .when(billingPort).createPayOrder(any(), anyString());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + blank.encounterId() + "/charges/submit")
                        .header("Authorization", residentBlank)
                        .header("Idempotency-Key", "idem-r3-blankpay-" + tagBlank)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));

        Mockito.reset(billingPort);
        closeEncounter(blank);
        String tagQuery = tag();
        Admitted queried = admit(tagQuery);
        String residentQuery = token("2001", RoleCode.RESIDENT, queried.wardCode());
        insertCharge(queried.encounterId(), "UNBILLED", null, "30.00");
        initiate(queried, residentQuery, tagQuery);
        submitPayer(queried, residentQuery, tagQuery, "88001", "idem-r3-qsub-" + tagQuery);
        doReturn(null).when(billingPort).queryPayOrder(anyString());
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + queried.encounterId() + "/account")
                        .header("Authorization", residentQuery))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));

        Mockito.reset(billingPort);
        closeEncounter(queried);
        String tagStaff = tag();
        Admitted staffDown = admit(tagStaff);
        String residentStaff = token("2001", RoleCode.RESIDENT, staffDown.wardCode());
        doThrow(new RuntimeException("医护目录超时")).when(staffPort).getDoctorByUser(anyString());
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + staffDown.encounterId() + "/charges/submit")
                        .header("Authorization", residentStaff)
                        .header("Idempotency-Key", "idem-r3-staff-" + tagStaff)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88001\"}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
    }

    @Test
    @DisplayName("H-02b：按住院记录只读反查出院流程，未发起返回 null，跨病区与管理员拒绝")
    void getDischargeByEncounterIsReadOnlyAndScoped() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data").value(nullValue()));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_discharge WHERE encounter_id = ?",
                Long.class, Long.parseLong(ctx.encounterId()))).isZero();

        String dischargeId = initiate(ctx, resident, tag);
        for (String token : List.of(
                resident,
                token("2002", RoleCode.ATTENDING, ctx.wardCode()),
                token("2003", RoleCode.CHIEF, ctx.wardCode()),
                token("2011", RoleCode.NURSE, ctx.wardCode()),
                token("2010", RoleCode.HEAD_NURSE, ctx.wardCode()),
                token("9100", RoleCode.QC_OFFICER, ctx.wardCode()))) {
            mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                            .header("Authorization", token))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.dischargeId", is(dischargeId)))
                    .andExpect(jsonPath("$.data.status", is("SUMMARY_PENDING")));
        }

        String admin = token("9001", RoleCode.ADMIN, ctx.wardCode());
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", admin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        String outsider = token("2001", RoleCode.RESIDENT, "W_OTHER");
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", outsider))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/encounters/999999999/discharge")
                        .header("Authorization", resident))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
        assertThat(dischargeColumn(dischargeId, "status")).isEqualTo("SUMMARY_PENDING");
    }

    @Test
    @DisplayName("C-06 先释放床位后，在院患者仍可完成出院")
    void releaseBeforeCompleteStillDischarges() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String headNurse = token("2010", RoleCode.HEAD_NURSE, ctx.wardCode());
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String dischargeId = initiate(ctx, resident, tag);
        submitPayer(ctx, resident, tag, "88001", "idem-rel-first-" + tag);
        signSummary(ctx, tag);
        Map<String, Object> assignment = jdbcTemplate.queryForMap(
                "SELECT id, version FROM bed_assignment WHERE encounter_id = ? AND status = 'ACTIVE'",
                Long.parseLong(ctx.encounterId()));
        mockMvc.perform(post("/api/inpatient/v1/bed-assignments/" + asLong(col(assignment, "id")) + "/release")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-rel-first-bed-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"出院前退床\",\"version\":" + ((Number) col(assignment, "version")).intValue() + "}"))
                .andExpect(status().isOk());
        assertThat(encounterStatus(ctx.encounterId())).isEqualTo("PENDING_DISCHARGE"); // D-11 发起后待出院

        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-rel-first-comp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("COMPLETED")));
        assertThat(encounterStatus(ctx.encounterId())).isEqualTo("DISCHARGED");
        assertThat(textAssignment(ctx.encounterId(), "status")).isEqualTo("RELEASED");
    }

    @Test
    @DisplayName("MAJOR-1R：H-03 与 C-06 并发无死锁，最终占床已释放")
    void completeAndReleaseDoNotDeadlock() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String headNurse = token("2010", RoleCode.HEAD_NURSE, ctx.wardCode());
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String dischargeId = initiate(ctx, resident, tag);
        submitPayer(ctx, resident, tag, "88001", "idem-lock-" + tag);
        signSummary(ctx, tag);
        Map<String, Object> assignment = jdbcTemplate.queryForMap(
                "SELECT id, version FROM bed_assignment WHERE encounter_id = ? AND status = 'ACTIVE'",
                Long.parseLong(ctx.encounterId()));
        String assignmentId = Long.toString(asLong(col(assignment, "id")));
        int assignmentVersion = ((Number) col(assignment, "version")).intValue();
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT bed_id FROM inpatient_encounter WHERE id = ?",
                Long.class, Long.parseLong(ctx.encounterId()));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        MvcResult completeResult;
        MvcResult releaseResult;
        try {
            Future<MvcResult> completing = pool.submit(() -> postWhenReady(
                    ready, start,
                    post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                            .header("Authorization", headNurse)
                            .header("Idempotency-Key", "idem-lock-comp-" + tag)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}")));
            Future<MvcResult> releasing = pool.submit(() -> postWhenReady(
                    ready, start,
                    post("/api/inpatient/v1/bed-assignments/" + assignmentId + "/release")
                            .header("Authorization", headNurse)
                            .header("Idempotency-Key", "idem-lock-rel-" + tag)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"并发释放床位\",\"version\":" + assignmentVersion + "}")));
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            completeResult = completing.get(30, TimeUnit.SECONDS);
            releaseResult = releasing.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            throw new AssertionError("并发请求没有返回业务响应", ex.getCause());
        } finally {
            pool.shutdownNow();
        }
        assertNoDeadlock(completeResult);
        assertNoDeadlock(releaseResult);
        int completeStatus = completeResult.getResponse().getStatus();
        int releaseStatus = releaseResult.getResponse().getStatus();
        assertThat(completeStatus == 200 || completeStatus == 409)
                .withFailMessage(completeResult.getResponse().getContentAsString())
                .isTrue();
        assertThat(releaseStatus == 200 || releaseStatus == 409)
                .withFailMessage(releaseResult.getResponse().getContentAsString())
                .isTrue();
        assertThat(completeStatus == 200 || releaseStatus == 200)
                .withFailMessage(completeResult.getResponse().getContentAsString() + "\n" + releaseResult.getResponse().getContentAsString())
                .isTrue();
        assertThat(textAssignment(ctx.encounterId(), "status")).isEqualTo("RELEASED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT current_encounter_id FROM bed WHERE id = ?",
                Long.class, bedId)).isNull();
        if (completeStatus == 200) {
            assertThat(encounterStatus(ctx.encounterId())).isEqualTo("DISCHARGED");
            assertThat(dischargeColumn(dischargeId, "status")).isEqualTo("COMPLETED");
        } else {
            assertThat(encounterStatus(ctx.encounterId())).isEqualTo("PENDING_DISCHARGE"); // D-11 发起后待出院
            assertThat(dischargeColumn(dischargeId, "status")).isNotEqualTo("COMPLETED");
        }
    }

    private MvcResult postWhenReady(CountDownLatch ready, CountDownLatch start, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        ready.countDown();
        assertThat(start.await(20, TimeUnit.SECONDS)).isTrue();
        return mockMvc.perform(request).andReturn();
    }

    private void assertNoDeadlock(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        assertThat(status).isNotEqualTo(500);
        String body = result.getResponse().getContentAsString();
        if (body != null && body.contains("\"code\"")) {
            assertThat(objectMapper.readTree(body).path("code").asInt()).isNotEqualTo(50012);
        }
    }

    private String textAssignment(String encounterId, String column) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM bed_assignment WHERE encounter_id = ?",
                String.class, Long.parseLong(encounterId));
    }

    /** 同一患者多场景建住院：上一场景断言完成后置 DISCHARGED，避免重复收住院拦截挡住下一场景建数据。 */
    private void closeEncounter(Admitted ctx) {
        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = ?",
                Long.parseLong(ctx.encounterId()));
    }

    private void rejectRefund(BillingPort.RefundView view) throws Exception {
        Mockito.reset(billingPort);
        String tag = tag();
        Admitted ctx = admit(tag);
        String resident = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        insertCharge(ctx.encounterId(), "UNBILLED", null, "150.00");
        String dischargeId = initiate(ctx, resident, tag);
        String payOrderNo = submitPayer(ctx, resident, tag, "88001", "idem-b3-sub-" + tag);
        billingPort.markPaid(payOrderNo);
        if (view == null) {
            doReturn(null).when(billingPort).refundPayOrder(any(), anyString());
        } else {
            doReturn(new BillingPort.RefundView(view.refundNo(), payOrderNo, view.refundAmount(), view.refundedAt(), view.status()))
                    .when(billingPort).refundPayOrder(any(), anyString());
        }
        int version = dischargeVersion(dischargeId, resident);
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/cancel")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-b3-cancel-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"退款结果异常\",\"version\":" + version + "}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        assertThat(countCharges(ctx.encounterId(), "REFUND_PENDING")).isEqualTo(1L);
        assertThat(dischargeColumn(dischargeId, "status")).isNotEqualTo("CANCELLED");
        mockMvc.perform(post("/api/inpatient/v1/discharges/" + dischargeId + "/complete")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-b3-comp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("退款处理中")));
        closeEncounter(ctx);
    }

    @Test
    @DisplayName("H-04 重开出院后收到旧取消请求：重放不再次取消，换键也不能绕过版本校验")
    void delayedCancelCannotUndoReopenedDischarge() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String doctor = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String id = initiate(ctx, doctor, tag);
        int originalVersion = dischargeVersion(id, doctor);
        String key = "idem-late-cancel-" + tag;
        cancelRequest(id, doctor, originalVersion, key)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));
        assertThat(encounterStatus(ctx.encounterId())).isEqualTo("IN_HOSPITAL");
        assertThat(initiate(ctx, doctor, tag + "-again")).isEqualTo(id);
        int reopenedVersion = dischargeVersion(id, doctor);
        assertThat(reopenedVersion).isGreaterThan(originalVersion);

        // 同键返回历史响应，不能把已重开的流程改回 CANCELLED。
        cancelRequest(id, doctor, originalVersion, key)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));
        cancelRequest(id, doctor, originalVersion, key + "-new")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));
        assertThat(dischargeVersion(id, doctor)).isEqualTo(reopenedVersion);
        assertThat(dischargeColumn(id, "status")).isEqualTo("SUMMARY_PENDING");
        assertThat(encounterStatus(ctx.encounterId())).isEqualTo("PENDING_DISCHARGE");
        assertThat(textAssignment(ctx.encounterId(), "status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("H-03 取消出院后不能再完成出院，原占床和未结费用保持不变")
    void completionAfterCancellationKeepsBedAndCharges() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String doctor = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        String nurse = token("2010", RoleCode.HEAD_NURSE, ctx.wardCode());
        long chargeId = insertCharge(ctx.encounterId(), "UNBILLED", null, "42.50");
        String id = initiate(ctx, doctor, tag);
        cancelRequest(id, doctor, dischargeVersion(id, doctor), "idem-abort-" + tag)
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/discharges/{id}/complete", id)
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-aborted-complete-" + tag)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(dischargeColumn(id, "status")).isEqualTo("CANCELLED");
        assertThat(encounterStatus(ctx.encounterId())).isEqualTo("IN_HOSPITAL");
        assertThat(textAssignment(ctx.encounterId(), "status")).isEqualTo("ACTIVE");
        assertThat(jdbcTemplate.queryForObject("""
                SELECT amount FROM inpatient_charge_item WHERE id = ? AND status = 'UNBILLED'
                AND settlement_no IS NULL AND pay_order_no IS NULL
                """, BigDecimal.class, chargeId)).isEqualByComparingTo("42.50");
    }

    @Test
    @DisplayName("H-07 提交结算后同键更换付款人被拒，原缴费单和应付费用不变")
    void settlementReplayCannotChangePayer() throws Exception {
        String tag = tag();
        Admitted ctx = admit(tag);
        String doctor = token("2001", RoleCode.RESIDENT, ctx.wardCode());
        long chargeId = insertCharge(ctx.encounterId(), "UNBILLED", null, "40.00");
        String id = initiate(ctx, doctor, tag);
        String key = "idem-change-payer-" + tag;
        String payOrder = submitPayer(ctx, doctor, tag, "88001", key);
        assertThat(payOrder).isNotBlank();
        int version = chargeVersion(chargeId);
        mockMvc.perform(post("/api/inpatient/v1/encounters/{id}/charges/submit", ctx.encounterId())
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"88002\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        verify(billingPort, times(1)).createPayOrder(any(), anyString());
        assertThat(dischargeColumn(id, "payer_user_id")).isEqualTo("88001");
        assertThat(dischargeColumn(id, "pay_order_no")).isEqualTo(payOrder);
        assertThat(chargeVersion(chargeId)).isEqualTo(version);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT amount FROM inpatient_charge_item WHERE id = ? AND status = 'SUBMITTED' AND pay_order_no = ?
                """, BigDecimal.class, chargeId, payOrder)).isEqualByComparingTo("40.00");
    }

    private ResultActions cancelRequest(String id, String doctor, int version, String key) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/discharges/{id}/cancel", id)
                .header("Authorization", doctor)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("reason", "继续住院观察", "version", version))));
    }

    private String submitPayer(Admitted ctx, String resident, String tag, String payer, String key) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/charges/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerUserId\":\"" + payer + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        return data.path("payOrderNo").isNull() ? null : data.path("payOrderNo").asText();
    }

    private String initiate(Admitted ctx, String resident, String tag) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/discharge")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-init-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedDischargeDate\":\"2026-12-21\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("dischargeId").asText();
    }

    private long insertCharge(String encounterId, String status, String settlementNo, String amount) {
        long id = IdWorker.getId();
        jdbcTemplate.update("""
                INSERT INTO inpatient_charge_item (
                    id, charge_key, encounter_id, source_type, item_code, item_name, quantity, unit,
                    unit_price, amount, charge_date, status, settlement_no, self_pay_flag, reimbursable_flag,
                    created_by, created_at, updated_at, version)
                VALUES (?, ?, ?, 'OTHER', 'LAB', '检验费', 1.000, '次', ?, ?, DATE '2026-12-21', ?, ?, 0, 1,
                        2001, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, "LAB:" + id, Long.parseLong(encounterId), new BigDecimal(amount), new BigDecimal(amount),
                status, settlementNo);
        return id;
    }

    private int dischargeVersion(String dischargeId, String token) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/inpatient/v1/discharges/" + dischargeId)
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("version").asInt();
    }

    private String encounterStatus(String encounterId) {
        return jdbcTemplate.queryForObject("SELECT status FROM inpatient_encounter WHERE id = ?", String.class, Long.parseLong(encounterId));
    }

    private long countCharges(String encounterId, String status) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND status = ?",
                Long.class, Long.parseLong(encounterId), status);
        return count == null ? 0L : count;
    }

    private String dischargeColumn(String dischargeId, String column) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM inpatient_discharge WHERE id = ?", String.class, Long.parseLong(dischargeId));
    }

    private String dischargeColumnByEncounter(String encounterId, String column) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM inpatient_discharge WHERE encounter_id = ?",
                String.class, Long.parseLong(encounterId));
    }

    private String dischargeIdOf(String encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM inpatient_discharge WHERE encounter_id = ?", String.class, Long.parseLong(encounterId));
    }

    private String text(long assignmentId, String column) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM bed_assignment WHERE id = ?", String.class, assignmentId);
    }

    private String instantText(long assignmentId) {
        Object value = jdbcTemplate.queryForObject(
                "SELECT ended_at FROM bed_assignment WHERE id = ?", Object.class, assignmentId);
        return String.valueOf(value);
    }

    private long chargeCount(long encounterId, String itemCode, String day) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND item_code = ? AND charge_date = ?",
                Long.class, encounterId, itemCode, java.sql.Date.valueOf(day));
        return count == null ? 0L : count;
    }

    private BigDecimal chargeAmount(long encounterId, String itemCode, String day) {
        return jdbcTemplate.queryForObject(
                "SELECT amount FROM inpatient_charge_item WHERE encounter_id = ? AND item_code = ? AND charge_date = ?",
                BigDecimal.class, encounterId, itemCode, java.sql.Date.valueOf(day));
    }

    private int chargeVersion(long chargeId) {
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_charge_item WHERE id = ?", Integer.class, chargeId);
        return version == null ? -1 : version;
    }

    private static Object col(Map<String, Object> row, String name) {
        if (row.containsKey(name)) {
            return row.get(name);
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        throw new IllegalStateException("缺少列 " + name);
    }

    private static long asLong(Object value) {
        return ((Number) value).longValue();
    }

    private String token(String userId, RoleCode role, String wardCode) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of(wardCode), "1001", "JWT"),
                Duration.ofMinutes(30));
    }

    private static String tag() {
        return "R" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private record Admitted(String encounterId, String wardCode) {
    }

    private Admitted admit(String tag) throws Exception {
        String wardCode = "WR" + tag;
        String admin = token("9001", RoleCode.ADMIN, wardCode);
        String resident = token("2001", RoleCode.RESIDENT, wardCode);
        String headNurse = token("2010", RoleCode.HEAD_NURSE, wardCode);

        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RTR_%s","typeName":"标准双人间","bedCount":2,"dailyFee":120.00,"status":"ACTIVE","sortNo":1}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));

        MvcResult clRes = mockMvc.perform(post("/api/inpatient/v1/config/care-levels")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-cl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"levelCode":"CLR_%s","levelName":"一级护理","levelOrder":1,"dailyFee":80.00,"status":"ACTIVE","sortNo":1}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String careLevelId = objectMapper.readTree(clRes.getResponse().getContentAsString()).path("data").path("careLevelId").asText();
        careLevelIds.add(Long.parseLong(careLevelId));

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"%s","wardName":"回归病区%s","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(wardCode, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
        wardIds.add(Long.parseLong(wardId));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-layout-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rooms":[{"roomNo":"H101","roomTypeId":"%s","floorNo":"1F","genderRestriction":"MIXED","isolationLevel":"NONE","beds":[{"bedCode":"H101-01","bedType":"STANDARD","status":"AVAILABLE"}]}]}
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());
        MvcResult bedsRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/beds")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andReturn();
        String bedId = objectMapper.readTree(bedsRes.getResponse().getContentAsString()).path("data").get(0).path("bedId").asText();

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"10001","sourceType":"INTERNAL","targetDepartmentId":"1001","applicantDepartmentId":"1001","preliminaryDiagnosisCode":"I20.0","preliminaryDiagnosisName":"不稳定型心绞痛机密诊断","admissionReason":"T5A回归%s"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-appsub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        encounterIds.add(Long.parseLong(encounterId));
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-bed-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\",\"mode\":\"OCCUPY\"}"))
                .andExpect(status().isCreated());
        MvcResult encDetail = mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId)
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andReturn();
        int encVersion = objectMapper.readTree(encDetail.getResponse().getContentAsString()).path("data").path("version").asInt();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"attendingDoctorId":"3003","residentDoctorId":"3001","careLevelId":"%s","version":%d}
                                """.formatted(careLevelId, encVersion)))
                .andExpect(status().isOk());
        return new Admitted(encounterId, wardCode);
    }

    private void signSummary(Admitted ctx, String tag) throws Exception {
        String admin = token("9001", RoleCode.ADMIN, ctx.wardCode());
        String attending = token("2003", RoleCode.ATTENDING, ctx.wardCode());
        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-tpl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"TPLR_%s","recordType":"DISCHARGE","name":"出院小结","templateVersion":"1.0","sectionSchema":{"sections":[{"code":"dischargeSummary","title":"出院情况与医嘱","required":true}]},"defaultContent":{"sections":[{"code":"dischargeSummary","title":"出院情况与医嘱","content":"症状好转准予出院","fields":{}}]},"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String templateId = objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();
        templateIds.add(Long.parseLong(templateId));
        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + ctx.encounterId() + "/emr-records")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-emr-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"templateId":"%s","recordType":"DISCHARGE","title":"出院小结","recordDate":"2026-12-21","recordSeq":1}
                                """.formatted(templateId)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode rec = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data");
        mockMvc.perform(post("/api/inpatient/v1/emr-records/" + rec.path("recordId").asText() + "/sign")
                        .header("Authorization", attending)
                        .header("Idempotency-Key", "idem-sign-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"versionId":"%s","attestation":"本人已核对出院小结内容","reviewed":true}
                                """.formatted(rec.path("currentVersionId").asText())))
                .andExpect(status().isOk());
    }
}
