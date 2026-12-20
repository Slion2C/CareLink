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
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T2B 模块 C（C-03~C-07）床位查询、硬约束推荐、乐观锁占床、释放与超上限加床二次审批契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class BedAllocationAndTempBedContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String tokenFor(String userId, RoleCode role, String departmentId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), departmentId, "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String createWardWithRooms(String adminToken, String suffix) throws Exception {
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-c-rt-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "STD_C_%s",
                                  "typeName": "标准双人间",
                                  "bedCount": 2,
                                  "dailyFee": 120.00,
                                  "status": "ACTIVE"
                                }
                                """.formatted(suffix)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-c-ward-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-C-%s",
                                  "wardName": "心内床位测试病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": true,
                                  "status": "ACTIVE"
                                }
                                """.formatted(suffix)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-c-layout-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "601",
                                      "roomTypeId": "%s",
                                      "floorNo": "6F",
                                      "genderRestriction": "FEMALE",
                                      "isolationLevel": "NONE",
                                      "beds": [
                                        {"bedCode": "601-01", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    },
                                    {
                                      "roomNo": "602",
                                      "roomTypeId": "%s",
                                      "floorNo": "6F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "CONTACT",
                                      "beds": [
                                        {"bedCode": "602-01", "bedType": "STANDARD", "status": "AVAILABLE"},
                                        {"bedCode": "602-02", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId, roomTypeId)))
                .andExpect(status().isOk());

        return wardId;
    }

    private String createPreAdmissionEncounter(String doctorToken, String headNurseToken, String patientId, String suffix) throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-c-app-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "床位分配测试入院",
                                  "priority": "NORMAL",
                                  "severity": "STABLE"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-c-sub-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult acceptRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-c-acc-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(acceptRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
    }

    @Test
    @DisplayName("C-03~C-06：空床筛选、推荐硬约束（禁异性房且不直接占床）、占床冲突 50006 与释放流转")
    void bedAvailabilityRecommendAssignConflictAndRelease() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, "1001");
        String doctor = tokenFor("2001", RoleCode.RESIDENT, "1001");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, "1001");

        String wardId = createWardWithRooms(admin, "MAIN");
        String enc1 = createPreAdmissionEncounter(doctor, headNurse, "10001", "E1"); // 10001 为男性患者
        String enc2 = createPreAdmissionEncounter(doctor, headNurse, "10002", "E2");

        // C-03 跨病区查可用隔离床 -> 仅命中 602 隔离房两床（排除 601 非隔离房）
        mockMvc.perform(get("/api/inpatient/v1/bed-availability")
                        .param("wardId", wardId)
                        .param("isolationRequired", "true")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.total", is(2)));

        // C-04 床位推荐：男性患者 10001 需要隔离 -> 必须过滤 601 女性非隔离房，且仅落 ai_recommendation 不直接占床
        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + enc1 + "/bed-recommendations")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c04-rec-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isolationRequired\": true, \"isolationType\": \"CONTACT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recommendationId", notNullValue()))
                .andExpect(jsonPath("$.data.candidates.length()", greaterThanOrEqualTo(1)))
                .andReturn();

        JsonNode recData = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data");
        String recommendationId = recData.path("recommendationId").asText();
        List<String> candidateCodes = recData.path("candidates").findValuesAsText("bedCode");
        assertThat(candidateCodes).doesNotContain("601-01");
        String targetBedId = recData.path("candidates").get(0).path("bedId").asText();

        // 推荐后床位仍必须是 AVAILABLE，不得直接占床
        String bedStatusAfterRec = jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE id = ?", String.class, Long.parseLong(targetBedId)
        );
        assertThat(bedStatusAfterRec).isEqualTo("AVAILABLE");

        // C-05 护士长采纳推荐预留床位（PRE_ADMISSION -> RESERVED）
        MvcResult assignRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + enc1 + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c05-assign-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "bedId": "%s",
                                  "recommendationId": "%s",
                                  "assignmentType": "ADMISSION",
                                  "reason": "按隔离推荐分床"
                                }
                                """.formatted(targetBedId, recommendationId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.status", is("RESERVED")))
                .andExpect(jsonPath("$.data.bedId", is(targetBedId)))
                .andReturn();
        String assignmentId = objectMapper.readTree(assignRes.getResponse().getContentAsString()).path("data").path("assignmentId").asText();

        // 同一床位再分给另一位患者 enc2 -> 必须返回 409 / 50006 BED_CONFLICT
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + enc2 + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c05-conflict-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "bedId": "%s",
                                  "assignmentType": "ADMISSION"
                                }
                                """.formatted(targetBedId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.BED_CONFLICT.getCode())));

        // C-06 释放预留床位 -> assignment=RELEASED，bed 回到 AVAILABLE
        mockMvc.perform(post("/api/inpatient/v1/bed-assignments/" + assignmentId + "/release")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c06-rel-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"患者暂缓入院释放预留床位\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("RELEASED")));

        String bedStatusAfterRel = jdbcTemplate.queryForObject(
                "SELECT status FROM bed WHERE id = ?", String.class, Long.parseLong(targetBedId)
        );
        assertThat(bedStatusAfterRel).isEqualTo("AVAILABLE");
    }

    @Test
    @DisplayName("C-07 & C-05 满床加床二次审批：常规加床 HEAD_NURSE 可批，达上限后非 CHIEF 返 403/50003，CHIEF 放行并记录 SECONDARY_REVIEW")
    void temporaryBedSecondaryApprovalGateByChief() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, "1001");
        String doctor = tokenFor("2001", RoleCode.RESIDENT, "1001");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, "1001");
        String chief = tokenFor("2004", RoleCode.CHIEF, "1001");

        String wardId = createWardWithRooms(admin, "TEMP");
        Long roomId = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '602'",
                Long.class, Long.parseLong(wardId)
        );
        String enc = createPreAdmissionEncounter(doctor, headNurse, "10001", "TEMP1");

        // 常规加床第 1、2 张（默认上限 2）：HEAD_NURSE 可批
        for (int i = 1; i <= 2; i++) {
            mockMvc.perform(post("/api/inpatient/v1/wards/" + wardId + "/temporary-beds")
                            .header("Authorization", headNurse)
                            .header("Idempotency-Key", "idem-c07-hn-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "roomId": "%d",
                                      "bedCode": "602-J%d",
                                      "reason": "病区满床常规加床%d"
                                    }
                                    """.formatted(roomId, i, i)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.bedType", is("TEMPORARY")))
                    .andExpect(jsonPath("$.data.isAddedBed", is(true)));
        }

        // 第 3 张（已达上限 2）：HEAD_NURSE 审批必须被硬拦截返回 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/wards/" + wardId + "/temporary-beds")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c07-overflow-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "roomId": "%d",
                                  "bedCode": "602-J3",
                                  "reason": "超上限加床测试"
                                }
                                """.formatted(roomId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 第 3 张由 CHIEF 二次审批放行 -> 201
        MvcResult overflowBedRes = mockMvc.perform(post("/api/inpatient/v1/wards/" + wardId + "/temporary-beds")
                        .header("Authorization", chief)
                        .header("Idempotency-Key", "idem-c07-overflow-chief")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "roomId": "%d",
                                  "bedCode": "602-J3",
                                  "reason": "危重患者科主任二次审批加床"
                                }
                                """.formatted(roomId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.bedCode", is("602-J3")))
                .andReturn();
        String overflowBedId = objectMapper.readTree(overflowBedRes.getResponse().getContentAsString()).path("data").path("bedId").asText();

        // 分配该超上限加床：非 CHIEF 拦截 403/50003，CHIEF 放行并记录 SECONDARY_REVIEW
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + enc + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c05-ovf-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "bedId": "%s",
                                  "assignmentType": "ADD_BED",
                                  "reason": "分配超上限加床"
                                }
                                """.formatted(overflowBedId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + enc + "/bed-assignments")
                        .header("Authorization", chief)
                        .header("Idempotency-Key", "idem-c05-ovf-chief")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "bedId": "%s",
                                  "assignmentType": "ADD_BED",
                                  "reason": "科主任终审分配加床"
                                }
                                """.formatted(overflowBedId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.approvalLevel", is("SECONDARY_REVIEW")))
                .andExpect(jsonPath("$.data.secondaryApprovedBy", is("2004")))
                .andExpect(jsonPath("$.data.secondaryApprovedAt", notNullValue()));
    }
}
