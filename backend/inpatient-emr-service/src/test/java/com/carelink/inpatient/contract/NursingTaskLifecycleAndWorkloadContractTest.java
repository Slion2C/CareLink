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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T3B 模块 E（E-01~E-06）护理任务队列、分派/开始/完成/跳过状态机、医嘱联动与工作量幂等重算契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class NursingTaskLifecycleAndWorkloadContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String tokenFor(String userId, RoleCode role, Set<String> wardIds) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wardIds, "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private record SetupContext(String wardId, String encounterId, String orderId) {
    }

    private SetupContext createVerifiedOrderWithTwoTasks(String tag) throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());

        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-e-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "RT_E_%s",
                                  "typeName": "护理测试双人间",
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
                        .header("Idempotency-Key", "idem-e-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-E-%s",
                                  "wardName": "心内护理测试病区",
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
                        .header("Idempotency-Key", "idem-e-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "801",
                                      "roomTypeId": "%s",
                                      "floorNo": "8F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [
                                        {"bedCode": "801-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());

        Long bedId = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '801-01'", Long.class, Long.parseLong(wardId));
        String doctor = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardId));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-e-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "护理任务闭环测试入院"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-e-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\": \"" + bedId + "\"}"))
                .andExpect(status().isOk());

        // 开立 BID × 1 天常规医嘱（2026-12-20 09:00 与 17:00 Asia/Shanghai），校对后生成 2 条常规护理任务
        MvcResult createOrderRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-e-ord-create-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "LONG",
                                  "startTime": "2026-12-20T01:00:00Z",
                                  "source": "MANUAL",
                                  "dryRun": false,
                                  "items": [
                                    {
                                      "itemType": "DRUG",
                                      "itemCode": "DRUG-NS-250",
                                      "itemName": "0.9%氯化钠注射液",
                                      "quantity": 1.000,
                                      "unit": "瓶",
                                      "unitPrice": 18.00,
                                      "dosage": "250ml",
                                      "frequencyCode": "BID",
                                      "routeCode": "IVGTT",
                                      "durationDays": 1,
                                      "highRisk": false,
                                      "skinTestRequired": false
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(createOrderRes.getResponse().getContentAsString()).path("data").path("orderId").asText();

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-e-ord-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e-ord-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 1}"))
                .andExpect(status().isOk());

        return new SetupContext(wardId, encounterId, orderId);
    }

    @Test
    @DisplayName("E-01~E-06：队列查询、护士长派工（拦截门诊护士/普通护士）、本人防越权开始、完成与跳过联动医嘱和费用 VOID（Phase 5 未执行不收费）、工作量幂等重算")
    void nursingTaskQueueAssignStartCompleteSkipAndIdempotentWorkload() throws Exception {
        SetupContext ctx = createVerifiedOrderWithTwoTasks("LIFE");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(ctx.wardId()));
        String nurse4011 = tokenFor("2011", RoleCode.NURSE, Set.of(ctx.wardId()));
        String nurse4012 = tokenFor("2012", RoleCode.NURSE, Set.of(ctx.wardId()));

        // 1. E-01 护士站任务队列查询
        MvcResult queueRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + ctx.wardId() + "/nursing-tasks")
                        .header("Authorization", headNurse)
                        .param("date", "2026-12-20")
                        .param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.items", hasSize(2)))
                .andReturn();

        JsonNode items = objectMapper.readTree(queueRes.getResponse().getContentAsString()).path("data").path("items");
        String task1Id = items.get(0).path("taskId").asText();
        String task1PlanId = items.get(0).path("planId").asText();
        String task2Id = items.get(1).path("taskId").asText();
        String task2PlanId = items.get(1).path("planId").asText();
        int task1Version = items.get(0).path("version").asInt();
        int task2Version = items.get(1).path("version").asInt();

        // 2. E-02 权限与住院护士准入拦截
        // 普通 NURSE 不可分派 -> 403/50003
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", nurse4011)
                        .header("Idempotency-Key", "idem-e02-nurse-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4011\", \"shiftCode\": \"DAY\", \"version\": " + task1Version + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 护士长分派给仅门诊护士 4013 -> 403/50003
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e02-outpatient-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4013\", \"shiftCode\": \"DAY\", \"version\": " + task1Version + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 护士长分派任务 1 给 4011（白班），任务 2 给 4012（小夜）
        MvcResult assign1Res = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e02-assign-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4011\", \"shiftCode\": \"DAY\", \"comment\": \"早班输液\", \"version\": " + task1Version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ASSIGNED")))
                .andExpect(jsonPath("$.data.assignedNurseId", is("4011")))
                .andExpect(jsonPath("$.data.assignedNurseName", notNullValue()))
                .andExpect(jsonPath("$.data.shiftCode", is("DAY")))
                .andReturn();
        int task1VerAfterAssign = objectMapper.readTree(assign1Res.getResponse().getContentAsString()).path("data").path("version").asInt();

        // 幂等重放原结果
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e02-assign-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4011\", \"shiftCode\": \"DAY\", \"comment\": \"早班输液\", \"version\": " + task1Version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.assignedNurseId", is("4011")));

        // 同键异体 -> 409/50008
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e02-assign-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4012\", \"shiftCode\": \"DAY\", \"comment\": \"早班输液\", \"version\": " + task1Version + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // 过期版本改派 -> 409/50007
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e02-stale-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4012\", \"shiftCode\": \"DAY\", \"version\": " + task1Version + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        MvcResult assign2Res = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task2Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-e02-assign-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4012\", \"shiftCode\": \"EVENING\", \"comment\": \"下午输液\", \"version\": " + task2Version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ASSIGNED")))
                .andExpect(jsonPath("$.data.assignedNurseId", is("4012")))
                .andReturn();
        int task2VerAfterAssign = objectMapper.readTree(assign2Res.getResponse().getContentAsString()).path("data").path("version").asInt();

        // 3. E-03 开始执行：他人任务禁止普通护士抢执
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/start")
                        .header("Authorization", nurse4012)
                        .header("Idempotency-Key", "idem-e03-steal-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + task1VerAfterAssign + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        MvcResult start1Res = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/start")
                        .header("Authorization", nurse4011)
                        .header("Idempotency-Key", "idem-e03-start-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + task1VerAfterAssign + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("IN_PROGRESS")))
                .andExpect(jsonPath("$.data.startedAt", notNullValue()))
                .andReturn();
        int task1VerAfterStart = objectMapper.readTree(start1Res.getResponse().getContentAsString()).path("data").path("version").asInt();

        // 4. E-04 完成任务 1 -> 计划 EXECUTED，医嘱因任务 2 未结束仍 ACTIVE
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/complete")
                        .header("Authorization", nurse4011)
                        .header("Idempotency-Key", "idem-e04-complete-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "COMPLETED",
                                  "result": {"pdaChecked": true, "bp": "120/78"},
                                  "note": "穿刺顺利，无外渗",
                                  "version": %d
                                }
                                """.formatted(task1VerAfterStart)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("COMPLETED")))
                .andExpect(jsonPath("$.data.executedAt", notNullValue()))
                .andExpect(jsonPath("$.data.executionNote", is("穿刺顺利，无外渗")));

        String plan1Status = jdbcTemplate.queryForObject(
                "SELECT status FROM order_execution_plan WHERE id = ?", String.class, Long.parseLong(task1PlanId));
        assertThat(plan1Status).isEqualTo("EXECUTED");

        String orderStatusMid = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_order WHERE id = ?", String.class, Long.parseLong(ctx.orderId()));
        assertThat(orderStatusMid).isEqualTo("ACTIVE");

        // 5. E-05 跳过任务 2 -> 计划 SKIPPED，对应费用 VOID（Phase 5 未执行不收费）（不删账），医嘱自动推进 COMPLETED
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task2Id + "/skip")
                        .header("Authorization", nurse4012)
                        .header("Idempotency-Key", "idem-e05-skip-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"患者外出影像检查未回\", \"version\": " + task2VerAfterAssign + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SKIPPED")))
                .andExpect(jsonPath("$.data.skipReason", is("患者外出影像检查未回")));

        String plan2Status = jdbcTemplate.queryForObject(
                "SELECT status FROM order_execution_plan WHERE id = ?", String.class, Long.parseLong(task2PlanId));
        assertThat(plan2Status).isEqualTo("SKIPPED");

        String charge2Status = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_charge_item WHERE source_type = 'ORDER_ITEM' AND source_id = ?",
                String.class, Long.parseLong(task2PlanId));
        assertThat(charge2Status).isEqualTo("VOID");

        String orderStatusFinal = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_order WHERE id = ?", String.class, Long.parseLong(ctx.orderId()));
        assertThat(orderStatusFinal).isEqualTo("COMPLETED");

        // 6. E-06 工作量统计与幂等重算（连查两次结果一致，数据库无重复行或脏累加）
        MvcResult wlRes1 = mockMvc.perform(get("/api/inpatient/v1/wards/" + ctx.wardId() + "/workload")
                        .header("Authorization", headNurse)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andReturn();
        MvcResult wlRes2 = mockMvc.perform(get("/api/inpatient/v1/wards/" + ctx.wardId() + "/workload")
                        .header("Authorization", headNurse)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andReturn();

        JsonNode wl1 = objectMapper.readTree(wlRes1.getResponse().getContentAsString()).path("data");
        JsonNode wl2 = objectMapper.readTree(wlRes2.getResponse().getContentAsString()).path("data");

        assertWorkloadEntry(wl1, "4011", "DAY", 1, 1, 0, 0, new BigDecimal("1.00"));
        assertWorkloadEntry(wl1, "4012", "EVENING", 1, 0, 1, 0, new BigDecimal("0.00"));
        assertWorkloadEntry(wl2, "4011", "DAY", 1, 1, 0, 0, new BigDecimal("1.00"));
        assertWorkloadEntry(wl2, "4012", "EVENING", 1, 0, 1, 0, new BigDecimal("0.00"));

        Integer dailyRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM nurse_workload_daily WHERE ward_id = ? AND stat_date = DATE '2026-12-20'",
                Integer.class, Long.parseLong(ctx.wardId()));
        assertThat(dailyRows).isEqualTo(2);
    }

    private void assertWorkloadEntry(
            JsonNode array,
            String nurseId,
            String shiftCode,
            int total,
            int completed,
            int skipped,
            int pending,
            BigDecimal expectedPoints
    ) {
        JsonNode matched = null;
        for (JsonNode row : array) {
            if (nurseId.equals(row.path("nurseId").asText()) && shiftCode.equals(row.path("shiftCode").asText())) {
                matched = row;
                break;
            }
        }
        assertThat(matched).as("工作量应包含 nurseId=%s shift=%s", nurseId, shiftCode).isNotNull();
        assertThat(matched.path("taskTotal").asInt()).isEqualTo(total);
        assertThat(matched.path("taskCompleted").asInt()).isEqualTo(completed);
        assertThat(matched.path("taskSkipped").asInt()).isEqualTo(skipped);
        assertThat(matched.path("taskPending").asInt()).isEqualTo(pending);
        assertThat(matched.path("taskTotal").asInt())
                .isEqualTo(matched.path("taskCompleted").asInt() + matched.path("taskSkipped").asInt() + matched.path("taskPending").asInt());
        assertThat(new BigDecimal(matched.path("workloadPoints").asText())).isEqualByComparingTo(expectedPoints);
        assertThat(matched.path("generatedAt").asText()).isNotBlank();
    }
}
