package com.carelink.inpatient.application.order;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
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

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class OrderSafetyRulesTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("临时医嘱不能停止，返回 409/50005 且状态保持 ACTIVE")
    void stoppingStatOrderConflicts() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String nurse = token("2011", RoleCode.NURSE);
        String encounterId = admit(admin, doctor, headNurse, "10001", "STAT", "801");
        String orderId = createAndSubmit(doctor, encounterId, "STAT", "LAB", "LAB-T3A-STAT", "T3A临时检验", "idem-t3a-stat");
        long version = versionOf(orderId);
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t3a-stat-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));
        long activeVersion = objectMapper.readTree(mockMvc.perform(get("/api/inpatient/v1/orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("version").asLong();

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/stop")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-stat-stop")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"临时医嘱误停\",\"version\":" + activeVersion + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));
    }

    @Test
    @DisplayName("过敏史未知的患者校对非药品检验医嘱可以放行")
    void unknownAllergyAllowsNonDrugLabVerify() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String nurse = token("2011", RoleCode.NURSE);
        String encounterId = admit(admin, doctor, headNurse, "10002", "ULAB", "802");
        String orderId = createAndSubmit(doctor, encounterId, "STAT", "LAB", "LAB-T3A-UNK", "T3A未知过敏检验", "idem-t3a-ulab");
        long version = versionOf(orderId);

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t3a-ulab-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andExpect(jsonPath("$.data.executionPlans.length()", is(1)));
    }

    @Test
    @DisplayName("执行计划抽屉数据源：待校对详情计划为空属正常，校对通过后详情可查到已生成计划")
    void executionPlansEmptyWhilePendingAndPresentAfterVerify() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String nurse = token("2011", RoleCode.NURSE);
        String encounterId = admit(admin, doctor, headNurse, "10001", "PLAN", "803");
        String orderId = createAndSubmit(doctor, encounterId, "STAT", "LAB", "LAB-PLAN", "执行计划检验", "idem-plan");

        // 待校对：计划尚未物化，详情（前端抽屉数据源）明确为空，前端据此提示「待护士校对」。
        mockMvc.perform(get("/api/inpatient/v1/orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PENDING_VERIFY")))
                .andExpect(jsonPath("$.data.executionPlans.length()", is(0)));

        long version = versionOf(orderId);
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-plan-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andExpect(jsonPath("$.data.executionPlans.length()", is(1)));

        // 校对后详情查询只按医嘱编号取计划（无日期/状态过滤），抽屉应能查到该计划。
        mockMvc.perform(get("/api/inpatient/v1/orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andExpect(jsonPath("$.data.executionPlans.length()", is(1)))
                .andExpect(jsonPath("$.data.executionPlans[0].orderId", is(orderId)));
    }

    private long versionOf(String orderId) {
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_order WHERE id = ?", Integer.class, Long.parseLong(orderId));
        return version == null ? 0L : version.longValue();
    }

    private String createAndSubmit(
            String doctor,
            String encounterId,
            String orderType,
            String itemType,
            String itemCode,
            String itemName,
            String keyPrefix
    ) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-new")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "%s",
                                  "startTime": "2026-12-20T02:00:00Z",
                                  "source": "MANUAL",
                                  "items": [
                                    {
                                      "itemType": "%s",
                                      "itemCode": "%s",
                                      "itemName": "%s",
                                      "quantity": 1.000,
                                      "unit": "次",
                                      "unitPrice": 12.00
                                    }
                                  ]
                                }
                                """.formatted(orderType, itemType, itemCode, itemName)))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("orderId").asText();
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        return orderId;
    }

    private String admit(String admin, String doctor, String headNurse, String patientId, String tag, String roomNo) throws Exception {
        MvcResult roomType = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_T3A_%s","typeName":"医嘱规则房","bedCount":1,"dailyFee":80.00,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(roomType.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        MvcResult ward = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"W-T3A-%s","wardName":"医嘱规则病区","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(ward.getResponse().getContentAsString()).path("data").path("wardId").asText();
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rooms":[{"roomNo":"%s","roomTypeId":"%s","floorNo":"8F","genderRestriction":"MIXED","isolationLevel":"NONE","beds":[{"bedCode":"%s-01","bedType":"STANDARD","status":"AVAILABLE"}]}]}
                                """.formatted(roomNo, roomTypeId, roomNo)))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, Long.parseLong(wardId), roomNo + "-01");
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"%s","sourceType":"INTERNAL","targetDepartmentId":"1001","applicantDepartmentId":"1001","admissionReason":"T3A-ORD-%s"}
                                """.formatted(patientId, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = objectMapper.readTree(application.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-asub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3a-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3a-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return encounterId;
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }
}
