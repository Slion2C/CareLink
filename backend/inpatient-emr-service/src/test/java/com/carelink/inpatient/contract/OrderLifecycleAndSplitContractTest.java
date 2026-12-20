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
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T3A 模块 D（D-01~D-08）医嘱生命周期、频次拆分、护士校对/驳回与长期停嘱 REFUND_PENDING 契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class OrderLifecycleAndSplitContractTest {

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

    private String createAdmittedEncounter(String admin, String doctor, String headNurse, String patientId, String tag) throws Exception {
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-d-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "RT_D_%s",
                                  "typeName": "标准双人间",
                                  "bedCount": 2,
                                  "dailyFee": 100.00,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-d-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-D-%s",
                                  "wardName": "心内医嘱测试病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-d-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "901",
                                      "roomTypeId": "%s",
                                      "floorNo": "9F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [
                                        {"bedCode": "901-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());

        Long bedId = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '901-01'", Long.class, Long.parseLong(wardId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "住院医嘱测试入院"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-d-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-d-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\": \"" + bedId + "\"}"))
                .andExpect(status().isOk());

        return encounterId;
    }

    @Test
    @DisplayName("D-01~D-08：dryRun 预览不写库、医生/护士角色边界、BID×2天拆4计划+4任务+记账、停嘱保留已执行并置未执行费用 REFUND_PENDING、驳回与取消")
    void orderDryRunSubmitVerifySplitStopRejectAndCancel() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String doctor = tokenFor("2001", RoleCode.RESIDENT);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        String nurse = tokenFor("2011", RoleCode.NURSE);
        String outpatientNurse = tokenFor("2013", RoleCode.NURSE); // 4013 仅门诊护士

        String encounterId = createAdmittedEncounter(admin, doctor, headNurse, "10001", "LIFE");

        String longOrderBody = """
                {
                  "orderType": "LONG",
                  "startTime": "2026-12-20T01:00:00Z",
                  "source": "MANUAL",
                  "dryRun": true,
                  "items": [
                    {
                      "itemType": "DRUG",
                      "itemCode": "DRUG-NS-500",
                      "itemName": "0.9%氯化钠注射液",
                      "quantity": 1.000,
                      "unit": "瓶",
                      "unitPrice": 25.00,
                      "dosage": "500ml",
                      "frequencyCode": "BID",
                      "routeCode": "IVGTT",
                      "durationDays": 2,
                      "highRisk": false,
                      "skinTestRequired": false
                    }
                  ]
                }
                """;

        // 1. D-01 dryRun=true：返回 4 条预览计划（BID × 2 天），但数据库不落库
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d01-dryrun")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(longOrderBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.executionPlans", hasSize(4)));

        Integer ordersAfterDryRun = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_order WHERE encounter_id = ?", Integer.class, Long.parseLong(encounterId)
        );
        assertThat(ordersAfterDryRun).isZero();

        // 护士不可开立医嘱 -> 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-d01-nurse-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(longOrderBody.replace("\"dryRun\": true", "\"dryRun\": false")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 2. D-01 正式建草稿 -> 201 DRAFT
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d01-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(longOrderBody.replace("\"dryRun\": true", "\"dryRun\": false")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status", is("DRAFT")))
                .andExpect(jsonPath("$.data.orderType", is("LONG")))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andReturn();
        JsonNode createdOrder = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data");
        String orderId = createdOrder.path("orderId").asText();

        // 3. D-04 提交校对（版本错 409/50007 -> 正确提交 PENDING_VERIFY）
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d04-badver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 99}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        MvcResult subRes = mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d04-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PENDING_VERIFY")))
                .andReturn();
        long verAfterSub = objectMapper.readTree(subRes.getResponse().getContentAsString()).path("data").path("version").asLong();

        // 4. D-07 权限硬边界：医生不可校对 403/50003；仅门诊护士（2013/4013）不可校对 403/50003
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d07-doc-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + verAfterSub + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", outpatientNurse)
                        .header("Idempotency-Key", "idem-d07-outnurse-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + verAfterSub + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 5. D-07 住院护士校对通过 -> ACTIVE，拆出 4 条计划 + 4 条护理任务 + 正常记账费用项
        MvcResult verRes = mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-d07-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + verAfterSub + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andExpect(jsonPath("$.data.verifiedBy", notNullValue()))
                .andExpect(jsonPath("$.data.executionPlans", hasSize(4)))
                .andReturn();
        long verAfterActive = objectMapper.readTree(verRes.getResponse().getContentAsString()).path("data").path("version").asLong();

        Integer taskCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM execution_task t JOIN order_execution_plan p ON t.plan_id = p.id WHERE p.order_id = ?",
                Integer.class, Long.parseLong(orderId)
        );
        assertThat(taskCount).isEqualTo(4);

        Integer chargeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND status = 'UNBILLED'",
                Integer.class, Long.parseLong(encounterId)
        );
        assertThat(chargeCount).isGreaterThanOrEqualTo(4);

        // ACTIVE 状态严禁调用 D-06 取消 -> 409 / 50005
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d06-active-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"执行中误取消\", \"version\": " + verAfterActive + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 6. 模拟第 1 条计划及任务已执行（EXECUTED / COMPLETED），随后 D-05 停止长期医嘱
        List<Long> planIds = jdbcTemplate.queryForList(
                "SELECT id FROM order_execution_plan WHERE order_id = ? ORDER BY plan_date ASC, sequence_no ASC",
                Long.class, Long.parseLong(orderId)
        );
        Long firstPlanId = planIds.get(0);
        jdbcTemplate.update("UPDATE order_execution_plan SET status = 'EXECUTED' WHERE id = ?", firstPlanId);
        jdbcTemplate.update("UPDATE execution_task SET status = 'COMPLETED' WHERE plan_id = ?", firstPlanId);

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/stop")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d05-stop-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"病情好转停止静脉补液\", \"version\": " + verAfterActive + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("STOPPED")))
                .andExpect(jsonPath("$.data.stopReason", is("病情好转停止静脉补液")));

        // 第 1 条保留 EXECUTED，其余 3 条未执行计划置 CANCELLED，且未执行费用标 REFUND_PENDING（不物理删除）
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM order_execution_plan WHERE id = ?", String.class, firstPlanId))
                .isEqualTo("EXECUTED");
        Integer cancelledPlans = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ? AND status = 'CANCELLED'",
                Integer.class, Long.parseLong(orderId)
        );
        assertThat(cancelledPlans).isEqualTo(3);

        Integer refundPendingCharges = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND status = 'REFUND_PENDING'",
                Integer.class, Long.parseLong(encounterId)
        );
        assertThat(refundPendingCharges).isGreaterThanOrEqualTo(3);

        // 7. D-08 护士驳回 + D-06 取消 RETURNED 医嘱
        String statOrderBody = """
                {
                  "orderType": "STAT",
                  "startTime": "2026-12-20T02:00:00Z",
                  "source": "MANUAL",
                  "items": [
                    {
                      "itemType": "LAB",
                      "itemCode": "LAB-CBC",
                      "itemName": "血常规急查",
                      "quantity": 1.000,
                      "unit": "次",
                      "unitPrice": 30.00
                    }
                  ]
                }
                """;
        MvcResult statRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d01-stat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(statOrderBody))
                .andExpect(status().isCreated())
                .andReturn();
        String statOrderId = objectMapper.readTree(statRes.getResponse().getContentAsString()).path("data").path("orderId").asText();

        MvcResult statSub = mockMvc.perform(post("/api/inpatient/v1/orders/" + statOrderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d04-stat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk())
                .andReturn();
        long statVer = objectMapper.readTree(statSub.getResponse().getContentAsString()).path("data").path("version").asLong();

        MvcResult rejRes = mockMvc.perform(post("/api/inpatient/v1/orders/" + statOrderId + "/reject")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-d08-rej")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"当日已采血常规请确认是否重复\", \"version\": " + statVer + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("RETURNED")))
                .andExpect(jsonPath("$.data.rejectReason", is("当日已采血常规请确认是否重复")))
                .andReturn();
        long verAfterRej = objectMapper.readTree(rejRes.getResponse().getContentAsString()).path("data").path("version").asLong();

        mockMvc.perform(post("/api/inpatient/v1/orders/" + statOrderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-d06-cancel-ret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"确属重复开立取消\", \"version\": " + verAfterRej + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));

        // D-02 列表 & D-03 详情
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", greaterThanOrEqualTo(2)));

        mockMvc.perform(get("/api/inpatient/v1/orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderId", is(orderId)))
                .andExpect(jsonPath("$.data.executionPlans", hasSize(4)));
    }
}
