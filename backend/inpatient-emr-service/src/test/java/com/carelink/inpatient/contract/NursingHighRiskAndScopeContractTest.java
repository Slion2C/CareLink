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
 * AGY T3B 模块 E 高危任务双核拦截、独立主核资质、异常执行分支（DELAYED/PARTIAL/PATIENT_REFUSED）与跨病区越权契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class NursingHighRiskAndScopeContractTest {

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

    private String createWard(String admin, String code, String name, String tag) throws Exception {
        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ehr-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "%s",
                                  "wardName": "%s",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """.formatted(code, name)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
    }

    private String createHighRiskTasksInWard(String admin, String wardId, String tag) throws Exception {
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ehr-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "RT_EHR_%s",
                                  "typeName": "高危测试单人间",
                                  "bedCount": 1,
                                  "dailyFee": 200.00,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ehr-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "701",
                                      "roomTypeId": "%s",
                                      "floorNo": "7F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [
                                        {"bedCode": "701-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());

        Long bedId = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '701-01'", Long.class, Long.parseLong(wardId));
        String doctor = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardId));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ehr-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "高危护理双核测试入院"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ehr-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ehr-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ehr-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\": \"" + bedId + "\"}"))
                .andExpect(status().isOk());

        // 开立高危医嘱（BID × 1 天，生成 2 条 highRisk=true, points=2.00 护理任务）
        MvcResult createOrderRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ehr-ord-create-" + tag)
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
                                      "itemCode": "DRUG-KCL-10",
                                      "itemName": "10%氯化钾注射液",
                                      "quantity": 1.000,
                                      "unit": "支",
                                      "unitPrice": 12.00,
                                      "dosage": "10ml",
                                      "frequencyCode": "BID",
                                      "routeCode": "IVGTT",
                                      "durationDays": 1,
                                      "highRisk": true,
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
                        .header("Idempotency-Key", "idem-ehr-ord-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ehr-ord-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 1}"))
                .andExpect(status().isOk());

        return orderId;
    }

    @Test
    @DisplayName("高危双核拦截（缺双核/自核/门诊双核）、独立主核资质放行 PARTIAL 与 DELAYED 重执、跨病区越权与 QC 只读隔离")
    void highRiskDoubleCheckSoloQualificationAndWardScopeGuard() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());
        String wardA = createWard(admin, "W-EHR-A", "高危测试A病区", "A");
        String wardB = createWard(admin, "W-EHR-B", "高危测试B病区", "B");
        createHighRiskTasksInWard(admin, wardA, "A");

        String headNurseA = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardA));
        String nurse4011A = tokenFor("2011", RoleCode.NURSE, Set.of(wardA));
        String nurse4012A = tokenFor("2012", RoleCode.NURSE, Set.of(wardA));
        String headNurseB = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardB));
        String qcOfficer = tokenFor("9007", RoleCode.QC_OFFICER, Set.of());

        // 1. 跨病区越权：仅授权 wardB 的护士长不可查询 wardA 队列或工作量 -> 403/50003
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardA + "/nursing-tasks")
                        .header("Authorization", headNurseB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardA + "/workload")
                        .header("Authorization", headNurseB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // QC_OFFICER 可只读查看全部病区队列与工作量
        MvcResult qcQueue = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardA + "/nursing-tasks")
                        .header("Authorization", qcOfficer)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(2)))
                .andReturn();
        JsonNode items = objectMapper.readTree(qcQueue.getResponse().getContentAsString()).path("data").path("items");
        String task1Id = items.get(0).path("taskId").asText();
        String task2Id = items.get(1).path("taskId").asText();
        int task1Ver = items.get(0).path("version").asInt();
        int task2Ver = items.get(1).path("version").asInt();
        assertThat(items.get(0).path("highRisk").asBoolean()).isTrue();

        // QC_OFFICER 写操作一律 403/50003；跨病区护士长分派 wardA 任务也 403/50003
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", qcOfficer)
                        .header("Idempotency-Key", "idem-ehr-qc-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4011\", \"shiftCode\": \"DAY\", \"version\": " + task1Ver + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurseB)
                        .header("Idempotency-Key", "idem-ehr-crossward-assign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4011\", \"shiftCode\": \"DAY\", \"version\": " + task1Ver + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 2. 分派高危任务 1 给 4011 并开始执行
        MvcResult a1 = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurseA)
                        .header("Idempotency-Key", "idem-ehr-assign-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4011\", \"shiftCode\": \"DAY\", \"version\": " + task1Ver + "}"))
                .andExpect(status().isOk())
                .andReturn();
        int t1Ver = objectMapper.readTree(a1.getResponse().getContentAsString()).path("data").path("version").asInt();

        MvcResult s1 = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/start")
                        .header("Authorization", nurse4011A)
                        .header("Idempotency-Key", "idem-ehr-start-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + t1Ver + "}"))
                .andExpect(status().isOk())
                .andReturn();
        t1Ver = objectMapper.readTree(s1.getResponse().getContentAsString()).path("data").path("version").asInt();

        // 2a. 高危任务缺失双核且无独立主核资质 -> 400/50001
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/complete")
                        .header("Authorization", nurse4011A)
                        .header("Idempotency-Key", "idem-ehr-no-dc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"COMPLETED\", \"note\": \"未填双核\", \"version\": " + t1Ver + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 2b. 高危任务同人自核（doubleCheckBy == 4011）-> 400/50001
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/complete")
                        .header("Authorization", nurse4011A)
                        .header("Idempotency-Key", "idem-ehr-self-dc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "COMPLETED",
                                  "result": {"doubleCheckBy": "4011"},
                                  "note": "同人自核拦截测试",
                                  "version": %d
                                }
                                """.formatted(t1Ver)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 2c. 门诊护士 4013 不可担任住院高危双核人 -> 403/50003
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/complete")
                        .header("Authorization", nurse4011A)
                        .header("Idempotency-Key", "idem-ehr-outpatient-dc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "COMPLETED",
                                  "result": {"doubleCheckBy": "4013"},
                                  "note": "门诊护士不可双核",
                                  "version": %d
                                }
                                """.formatted(t1Ver)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 2d. 合法第二核对护士 4010 双核完成 -> 200，落库 doubleCheckBy 与 doubleCheckAt
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/complete")
                        .header("Authorization", nurse4011A)
                        .header("Idempotency-Key", "idem-ehr-valid-dc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "COMPLETED",
                                  "result": {"doubleCheckBy": "4010", "pdaChecked": true},
                                  "note": "双人核对滴速与浓度无误",
                                  "version": %d
                                }
                                """.formatted(t1Ver)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("COMPLETED")))
                .andExpect(jsonPath("$.data.doubleCheckBy", is("4010")))
                .andExpect(jsonPath("$.data.doubleCheckAt", notNullValue()));

        // 3. 高危任务 2：先暂缓（DELAYED 不强制双核）-> 允许再次开始 -> 凭 nurse_zone.allow_solo_high_risk=1 独立完成 PARTIAL
        MvcResult a2 = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task2Id + "/assign")
                        .header("Authorization", headNurseA)
                        .header("Idempotency-Key", "idem-ehr-assign-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4012\", \"shiftCode\": \"EVENING\", \"version\": " + task2Ver + "}"))
                .andExpect(status().isOk())
                .andReturn();
        int t2Ver = objectMapper.readTree(a2.getResponse().getContentAsString()).path("data").path("version").asInt();

        MvcResult d2 = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task2Id + "/complete")
                        .header("Authorization", nurse4012A)
                        .header("Idempotency-Key", "idem-ehr-delay-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"DELAYED\", \"note\": \"患者复查血钾结果待回\", \"version\": " + t2Ver + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("DELAYED")))
                .andReturn();
        t2Ver = objectMapper.readTree(d2.getResponse().getContentAsString()).path("data").path("version").asInt();

        // DELAYED 后允许重新开始执行
        MvcResult s2 = mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task2Id + "/start")
                        .header("Authorization", nurse4012A)
                        .header("Idempotency-Key", "idem-ehr-restart-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + t2Ver + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("IN_PROGRESS")))
                .andReturn();
        t2Ver = objectMapper.readTree(s2.getResponse().getContentAsString()).path("data").path("version").asInt();

        // 在 nurse_zone 赋予 4012 在 wardA 的独立高危主核资质（allow_solo_high_risk = 1）
        jdbcTemplate.update(
                "INSERT INTO nurse_zone (id, ward_id, zone_code, zone_name, primary_nurse_id, primary_nurse_name, allow_solo_high_risk, status) " +
                        "VALUES (?, ?, 'A', 'A区', 4012, '住院护士', 1, 'ACTIVE')",
                990001L, Long.parseLong(wardA));

        // 4012 不传 doubleCheckBy 提交 PARTIAL -> 200 放行，工作量按 0.5 * 2.00 = 1.00 折算
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task2Id + "/complete")
                        .header("Authorization", nurse4012A)
                        .header("Idempotency-Key", "idem-ehr-solo-partial-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"PARTIAL\", \"note\": \"滴注半量后局部不适暂停\", \"version\": " + t2Ver + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PARTIAL")));

        MvcResult wlRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardA + "/workload")
                        .header("Authorization", headNurseA)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andReturn();
        JsonNode wl = objectMapper.readTree(wlRes.getResponse().getContentAsString()).path("data");
        BigDecimal p4011 = null;
        BigDecimal p4012 = null;
        for (JsonNode row : wl) {
            if ("4011".equals(row.path("nurseId").asText())) {
                p4011 = new BigDecimal(row.path("workloadPoints").asText());
            } else if ("4012".equals(row.path("nurseId").asText())) {
                p4012 = new BigDecimal(row.path("workloadPoints").asText());
            }
        }
        assertThat(p4011).isNotNull().isEqualByComparingTo("2.00");
        assertThat(p4012).isNotNull().isEqualByComparingTo("1.00");
    }
}
