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
 * AGY T2C 模块 B（B-01~B-07）全链路入院、转科/转床、床位历史、时间轴与住院摘要契约红灯测试（严禁 Grok 删改断言）：
 * 完整跑通联调第 3 步端到端链路（A-01 -> A-04 -> A-05 -> C-05 -> B-03 -> B-04 -> B-05/06/07）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class EncounterLifecycleContractTest {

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

    @Test
    @DisplayName("联调第 3 步全链路：A-01→A-04→A-05→C-05→B-03 正式入院→B-04 原子转床→B-01/02/05/06/07 查询")
    void endToEndAdmissionAdmitTransferHistoryTimelineAndSummary() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, "1001");
        String doctor = tokenFor("2001", RoleCode.RESIDENT, "1001");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, "1001");

        // 0. 准备护理级别、房型、病区与两张空床（801-01, 801-02）
        MvcResult clRes = mockMvc.perform(post("/api/inpatient/v1/config/care-levels")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-b-cl-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "levelCode": "L1_B_TEST",
                                  "levelName": "一级护理",
                                  "levelOrder": 2,
                                  "dailyFee": 80.00,
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String careLevelId = objectMapper.readTree(clRes.getResponse().getContentAsString()).path("data").path("careLevelId").asText();

        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-b-rt-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "DOUBLE_B_TEST",
                                  "typeName": "标准双人间",
                                  "bedCount": 2,
                                  "dailyFee": 120.00,
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-b-ward-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-B-TEST",
                                  "wardName": "心内科入院测试病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": false,
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-b-lay-1")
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
                                        {"bedCode": "801-01", "bedType": "STANDARD", "status": "AVAILABLE"},
                                        {"bedCode": "801-02", "bedType": "STANDARD", "status": "AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId)))
                .andExpect(status().isOk());

        Long bed1Id = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '801-01'", Long.class, Long.parseLong(wardId));
        Long bed2Id = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '801-02'", Long.class, Long.parseLong(wardId));

        // 1. A-01 -> A-04 -> A-05 -> C-05 预留 801-01
        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-b-a01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "OUTPATIENT",
                                  "sourceRegistrationId": "50001",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "preliminaryDiagnosisCode": "I20.0",
                                  "preliminaryDiagnosisName": "不稳定型心绞痛",
                                  "admissionReason": "胸痛反复发作需住院诊疗"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-b-a04")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-b-a05")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        String inpatientNo = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("inpatientNo").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-b-c05")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\": \"" + bed1Id + "\", \"assignmentType\": \"ADMISSION\"}"))
                .andExpect(status().isCreated());

        // PRE_ADMISSION 尚未正式入院，禁止调 B-04 转床 -> 409 / 50005
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/transfer")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-b-b04-early")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "targetWardId": "%s",
                                  "targetBedId": "%d",
                                  "reason": "未入院误转床",
                                  "version": 1
                                }
                                """.formatted(wardId, bed2Id)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 2. B-03 确认到院并正式入院（ADMIN 越权拒绝 403/50003；HEAD_NURSE 正常放行）
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-b-b03-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        MvcResult admitRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-b-b03-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "attendingDoctorId": "3003",
                                  "residentDoctorId": "3001",
                                  "careLevelId": "%s"
                                }
                                """.formatted(careLevelId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.status", is("IN_HOSPITAL")))
                .andExpect(jsonPath("$.data.admissionTime", notNullValue()))
                .andExpect(jsonPath("$.data.attendingDoctorId", is("3003")))
                .andExpect(jsonPath("$.data.bedId", is(String.valueOf(bed1Id))))
                .andReturn();
        JsonNode admitted = objectMapper.readTree(admitRes.getResponse().getContentAsString()).path("data");
        long admittedVer = admitted.path("version").asLong();

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, bed1Id)).isEqualTo("OCCUPIED");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM inpatient_application WHERE id = ?", String.class, Long.parseLong(appId))).isEqualTo("ADMITTED");

        // 3. B-04 原子转床 801-01 -> 801-02（版本冲突 50007 + 正常转床 200）
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/transfer")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-b-b04-badver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "targetWardId": "%s",
                                  "targetBedId": "%d",
                                  "reason": "患者调床",
                                  "version": 99
                                }
                                """.formatted(wardId, bed2Id)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/transfer")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-b-b04-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "targetWardId": "%s",
                                  "targetBedId": "%d",
                                  "reason": "监护需要调整至邻床",
                                  "version": %d
                                }
                                """.formatted(wardId, bed2Id, admittedVer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bedId", is(String.valueOf(bed2Id))));

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, bed1Id)).isEqualTo("CLEANING");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, bed2Id)).isEqualTo("OCCUPIED");

        // 4. B-01 列表、B-02 详情、B-05 床位历史、B-06 时间轴、B-07 摘要
        mockMvc.perform(get("/api/inpatient/v1/encounters")
                        .param("status", "IN_HOSPITAL")
                        .param("wardId", wardId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.items[0].inpatientNo", is(inpatientNo)));

        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encounterId", is(encounterId)))
                .andExpect(jsonPath("$.data.sourceRegistrationId", is("50001")));

        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(2)));

        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/timeline")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", greaterThanOrEqualTo(2)));

        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/summary")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encounterId", is(encounterId)))
                .andExpect(jsonPath("$.data.inpatientNo", is(inpatientNo)))
                .andExpect(jsonPath("$.data.status", is("IN_HOSPITAL")))
                .andExpect(jsonPath("$.data.generatedAt", notNullValue()));
    }
}
