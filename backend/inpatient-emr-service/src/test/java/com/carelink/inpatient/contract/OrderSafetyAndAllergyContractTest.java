package com.carelink.inpatient.contract;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T3A 模块 D 医疗与财务安全红线契约红灯测试（严禁 Grok 删改断言）：
 * 验证 HAS_ALLERGY 命中拦截、UNKNOWN 过敏拦截药品医嘱（D-01/D-15：提交预检拦截，
 * UNKNOWN 永不因欠费绕过放行，debtBypassFlag 自报无欠费事实/未授权拒绝）、COM-13 失败绝不伪装无过敏。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class OrderSafetyAndAllergyContractTest {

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

    private String setupEncounter(String admin, String doctor, String headNurse, String patientId, String tag) throws Exception {
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ds-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeCode\":\"RT_DS_" + tag + "\",\"typeName\":\"单人间\",\"bedCount\":1,\"dailyFee\":120.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ds-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardCode\":\"W-DS-" + tag + "\",\"wardName\":\"安全测试病区\",\"departmentId\":\"1001\",\"genderPolicy\":\"MIXED\",\"isolationSupported\":false,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ds-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rooms\":[{\"roomNo\":\"911\",\"roomTypeId\":\"" + roomTypeId + "\",\"floorNo\":\"9F\",\"genderRestriction\":\"MIXED\",\"isolationLevel\":\"NONE\",\"beds\":[{\"bedCode\":\"911-01\",\"bedType\":\"STANDARD\",\"status\":\"AVAILABLE\"}]}]}"))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '911-01'", Long.class, Long.parseLong(wardId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ds-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientId\":\"" + patientId + "\",\"sourceType\":\"INTERNAL\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"过敏安全测试\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ds-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ds-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ds-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return encounterId;
    }

    private String createAndSubmitDrugOrder(String doctor, String encounterId, String drugName, boolean debtBypass, String tag) throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ds-ord-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "STAT",
                                  "startTime": "2026-12-20T02:30:00Z",
                                  "source": "MANUAL",
                                  "debtBypassFlag": %s,
                                  "isVerbal": %s,
                                  "items": [
                                    {
                                      "itemType": "DRUG",
                                      "itemCode": "DRUG-%s",
                                      "itemName": "%s",
                                      "quantity": 1.000,
                                      "unit": "支",
                                      "unitPrice": 88.00,
                                      "highRisk": true
                                    }
                                  ]
                                }
                                """.formatted(debtBypass, debtBypass, tag, drugName)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data").path("orderId").asText();
    }

    @Test
    @DisplayName("COM-13 过敏硬拦截：青霉素命中提交预检 409/50005、UNKNOWN 提交预检 409/50005、UNKNOWN 欠费自报不放行、COM-13 故障 424/50010")
    void allergyBlockAtSubmitAndDebtClaimNeverBypassesUnknown() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String doctor = tokenFor("2001", RoleCode.RESIDENT);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        String nurse = tokenFor("2011", RoleCode.NURSE);

        // 1. 青霉素过敏患者（10005）开具“注射用青霉素钠” -> D-15 提交预检硬拦截 409 / 50005
        String encAllergy = setupEncounter(admin, doctor, headNurse, "10005", "ALG");
        String penOrderId = createAndSubmitDrugOrder(doctor, encAllergy, "注射用青霉素钠", false, "PEN");
        mockMvc.perform(post("/api/inpatient/v1/orders/" + penOrderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ds-sub-pen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 2. UNKNOWN 过敏患者（10002）普通药品医嘱 -> D-15 提交预检硬拦截 409 / 50005（禁止冒充无过敏）
        String encUnknown = setupEncounter(admin, doctor, headNurse, "10002", "UNK");
        String regDrugId = createAndSubmitDrugOrder(doctor, encUnknown, "头孢曲松钠", false, "UNKREG");
        mockMvc.perform(post("/api/inpatient/v1/orders/" + regDrugId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ds-sub-unkreg")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 3. UNKNOWN 患者自报 debtBypassFlag/isVerbal（无欠费事实、住院医师未授权、无理由）
        //    -> 服务端判定拒绝开立，UNKNOWN 永不因欠费绕过放行。
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encUnknown + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ds-ord-rescue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "STAT",
                                  "startTime": "2026-12-20T02:30:00Z",
                                  "source": "MANUAL",
                                  "debtBypassFlag": true,
                                  "isVerbal": true,
                                  "items": [
                                    {
                                      "itemType": "DRUG",
                                      "itemCode": "DRUG-RESCUE",
                                      "itemName": "肾上腺素注射液",
                                      "quantity": 1.000,
                                      "unit": "支",
                                      "unitPrice": 88.00,
                                      "highRisk": false
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 4. COM-13 过敏服务异常患者（10004）开药品医嘱 -> 禁止冒充无过敏，返回 424 / 50010
        String encFail = setupEncounter(admin, doctor, headNurse, "10004", "FAIL");
        String failDrugId = createAndSubmitDrugOrder(doctor, encFail, "阿莫西林胶囊", false, "FAIL");
        mockMvc.perform(post("/api/inpatient/v1/orders/" + failDrugId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-ds-sub-fail")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
    }
}
