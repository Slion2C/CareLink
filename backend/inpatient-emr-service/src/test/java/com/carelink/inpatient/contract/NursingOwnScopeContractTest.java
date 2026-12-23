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
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 护理任务与工作量本人范围契约测试：
 * 普通护士（NURSE）只能查询自己的护理任务与工作量，即使显式传其他 nurseId 也不能越权看到他人数据；
 * 护士长（HEAD_NURSE）与质控员（QC_OFFICER）保持全病区只读/管理视图。
 * 严禁编码实现方删改断言。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class NursingOwnScopeContractTest {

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

    @Test
    @DisplayName("普通护士只能看到自己的护理任务与工作量，护士长/质控可看全病区")
    void nurseOnlySeesOwnTasksAndWorkload() throws Exception {
        String tag = Long.toString(System.nanoTime() % 1_000_000);
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of());

        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-own-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "RT_OWN_%s",
                                  "typeName": "本人范围测试双人间",
                                  "bedCount": 2,
                                  "dailyFee": 100.00,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString())
                .path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-own-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-OWN-%s",
                                  "wardName": "心内本人范围测试病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString())
                .path("data").path("wardId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-own-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "802",
                                      "roomTypeId": "%s",
                                      "floorNo": "8F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [
                                        {"bedCode": "802-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());

        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = '802-01'",
                Long.class,
                Long.parseLong(wardId));
        String doctor = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardId));
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardId));
        String nurse4011 = tokenFor("2011", RoleCode.NURSE, Set.of(wardId));
        String nurse4012 = tokenFor("2012", RoleCode.NURSE, Set.of(wardId));
        String qcOfficer = tokenFor("9007", RoleCode.QC_OFFICER, Set.of());

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-own-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "护理本人范围测试入院"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString())
                .path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-own-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-own-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString())
                .path("data").path("encounterId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-own-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\": \"" + bedId + "\"}"))
                .andExpect(status().isOk());

        MvcResult createOrderRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-own-ord-create-" + tag)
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
        String orderId = objectMapper.readTree(createOrderRes.getResponse().getContentAsString())
                .path("data").path("orderId").asText();

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-own-ord-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-own-ord-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 1}"))
                .andExpect(status().isOk());

        MvcResult queueRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", headNurse)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode queueItems = objectMapper.readTree(queueRes.getResponse().getContentAsString())
                .path("data").path("items");
        assertThat(queueItems.size()).isEqualTo(2);
        String task1Id = queueItems.get(0).path("taskId").asText();
        int task1Version = queueItems.get(0).path("version").asInt();
        String task2Id = queueItems.get(1).path("taskId").asText();
        int task2Version = queueItems.get(1).path("version").asInt();

        // 护士长把任务 1 分派给 4011（白班），任务 2 分派给 4012（小夜班）
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task1Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-own-assign-1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4011\", \"shiftCode\": \"DAY\", \"version\": " + task1Version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.assignedNurseId", is("4011")));
        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/" + task2Id + "/assign")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-own-assign-2-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nurseId\": \"4012\", \"shiftCode\": \"EVENING\", \"version\": " + task2Version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.assignedNurseId", is("4012")));

        // 护士长可看全病区 2 条任务
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", headNurse)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()", is(2)));

        // 护士 4011 只能看到自己的任务（即使显式传 nurseId=4012 也不得看到他人任务）
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", nurse4011)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()", is(1)))
                .andExpect(jsonPath("$.data.items[0].assignedNurseId", is("4011")))
                .andExpect(jsonPath("$.data.items[0].taskId", is(task1Id)));

        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", nurse4011)
                        .param("date", "2026-12-20")
                        .param("nurseId", "4012"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()", is(1)))
                .andExpect(jsonPath("$.data.items[0].assignedNurseId", is("4011")));

        // 护士 4012 只能看到任务 2
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", nurse4012)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()", is(1)))
                .andExpect(jsonPath("$.data.items[0].assignedNurseId", is("4012")))
                .andExpect(jsonPath("$.data.items[0].taskId", is(task2Id)));

        // 护士长按 nurseId 过滤仍然有效
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", headNurse)
                        .param("date", "2026-12-20")
                        .param("nurseId", "4011"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()", is(1)))
                .andExpect(jsonPath("$.data.items[0].assignedNurseId", is("4011")));

        // 质控员只读可看全病区任务
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", qcOfficer)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()", is(2)));

        // 工作量：护士长/质控看到 4011 与 4012，两个普通护士各自只看到自己
        MvcResult headWlRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/workload")
                        .header("Authorization", headNurse)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andReturn();
        Set<String> headWorkloadNurseIds = nurseIdsOf(headWlRes);
        assertThat(headWorkloadNurseIds).contains("4011", "4012");

        MvcResult qcWlRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/workload")
                        .header("Authorization", qcOfficer)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(nurseIdsOf(qcWlRes)).contains("4011", "4012");

        MvcResult nurse4011WlRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/workload")
                        .header("Authorization", nurse4011)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode nurse4011Rows = objectMapper.readTree(nurse4011WlRes.getResponse().getContentAsString()).path("data");
        assertThat(nurse4011Rows.size()).isGreaterThan(0);
        for (JsonNode row : nurse4011Rows) {
            assertThat(row.path("nurseId").asText()).isEqualTo("4011");
        }

        MvcResult nurse4012WlRes = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/workload")
                        .header("Authorization", nurse4012)
                        .param("date", "2026-12-20"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode nurse4012Rows = objectMapper.readTree(nurse4012WlRes.getResponse().getContentAsString()).path("data");
        assertThat(nurse4012Rows.size()).isGreaterThan(0);
        for (JsonNode row : nurse4012Rows) {
            assertThat(row.path("nurseId").asText()).isEqualTo("4012");
        }

        // 无可用护士档案的 NURSE 账号访问必须被拒绝
        String unknownNurse = tokenFor("9999", RoleCode.NURSE, Set.of(wardId));
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/nursing-tasks")
                        .header("Authorization", unknownNurse)
                        .param("date", "2026-12-20"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/workload")
                        .header("Authorization", unknownNurse)
                        .param("date", "2026-12-20"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    private Set<String> nurseIdsOf(MvcResult result) throws Exception {
        JsonNode rows = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        Set<String> ids = new HashSet<>();
        for (JsonNode row : rows) {
            ids.add(row.path("nurseId").asText());
        }
        return ids;
    }
}
