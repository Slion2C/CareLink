package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.PayInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubBillingPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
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

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY Wave 7A（三组联合 v2.0 过敏史主域 ALG-01~05 / SH-EMR-01 + COM-18 / 替换 COM-13 + PAY-C04）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AllergyAndThreeGroupPortsContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PatientPort patientPort;
    @Autowired private BillingPort billingPort;

    private final List<Long> patientIdsToClean = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long encId : encounterIds) {
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM order_execution_plan WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM order_item WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encId);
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
        for (Long pid : patientIdsToClean) {
            jdbcTemplate.update("DELETE FROM allergy_event WHERE patient_id = ?", pid);
            jdbcTemplate.update("DELETE FROM patient_allergy WHERE patient_id = ?", pid);
            jdbcTemplate.update("DELETE FROM allergy_profile WHERE patient_id = ?", pid);
        }
        encounterIds.clear();
        applicationIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
        patientIdsToClean.clear();
    }

    private String tokenFor(String userId, RoleCode role) {
        return tokenFor(userId, role, Set.of());
    }

    private String tokenFor(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private String setupEncounter(String admin, String doctor, String headNurse, String patientId, String tag) throws Exception {
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-w7a-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeCode\":\"RT_W7A_" + tag + "\",\"typeName\":\"单人间\",\"bedCount\":1,\"dailyFee\":100.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-w7a-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardCode\":\"W-W7A-" + tag + "\",\"wardName\":\"过敏联调病区\",\"departmentId\":\"1001\",\"genderPolicy\":\"MIXED\",\"isolationSupported\":false,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
        wardIds.add(Long.parseLong(wardId));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-w7a-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rooms\":[{\"roomNo\":\"701\",\"roomTypeId\":\"" + roomTypeId + "\",\"floorNo\":\"7F\",\"genderRestriction\":\"MIXED\",\"isolationLevel\":\"NONE\",\"beds\":[{\"bedCode\":\"701-01\",\"bedType\":\"STANDARD\",\"status\":\"AVAILABLE\"}]}]}"))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '701-01'", Long.class, Long.parseLong(wardId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7a-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientId\":\"" + patientId + "\",\"sourceType\":\"INTERNAL\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"过敏测试\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7a-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-w7a-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        encounterIds.add(Long.parseLong(encounterId));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-w7a-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return encounterId;
    }

    @Test
    @DisplayName("ALG-01/02/04 + COM-18：患者本人默认 UNKNOWN、自报 PENDING、本人改待核；非本人与改医护项 403、患者无权复核/查历史")
    void patientSelfReportUpdateAndCom18Isolation() throws Exception {
        long patientId = 10001L;
        patientIdsToClean.add(patientId);
        String selfToken = tokenFor("10001", RoleCode.PATIENT);
        String otherPatient = tokenFor("10002", RoleCode.PATIENT);
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        String nurse = tokenFor("2011", RoleCode.NURSE);
        String tag = UUID.randomUUID().toString().substring(0, 6);
        String encounterId = setupEncounter(admin, doctor, headNurse, "10001", tag);

        // 1. COM-18：未初始化档案时本人查询必须返回 UNKNOWN（绝不冒充 NONE_KNOWN）
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", selfToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andExpect(jsonPath("$.data.allergyStatus", is("UNKNOWN")))
                .andExpect(jsonPath("$.data.version", is(0)))
                .andExpect(jsonPath("$.data.items", hasSize(0)));

        // 2. 非本人 PATIENT 访问必须被 COM-18 拒绝 403 / 50003
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", otherPatient))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 3. 本人自报过敏记录 -> 201、PENDING、sourceType=SELF_REPORTED，allergyStatus 保持 UNKNOWN（未复核不自动 HAS_ALLERGY）
        MvcResult selfCreate = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", selfToken)
                        .header("Idempotency-Key", "idem-alg-self-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "allergyType": "DRUG",
                                  "allergenName": "磺胺",
                                  "reaction": "皮疹",
                                  "severity": "MODERATE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status", is("PENDING")))
                .andExpect(jsonPath("$.data.allergyStatus", is("UNKNOWN")))
                .andExpect(jsonPath("$.data.version", is(1)))
                .andReturn();
        String selfAllergyId = objectMapper.readTree(selfCreate.getResponse().getContentAsString())
                .path("data").path("allergyId").asText();
        assertThat(selfAllergyId).isNotBlank();

        // 4. 本人修改自己上报的待核记录 -> 成功且 version 递增至 2
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + selfAllergyId)
                        .header("Authorization", selfToken)
                        .header("Idempotency-Key", "idem-alg-upd-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 1,
                                  "reaction": "全身皮疹伴瘙痒",
                                  "severity": "SEVERE"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is(2)))
                .andExpect(jsonPath("$.data.items[0].severity", is("SEVERE")))
                .andExpect(jsonPath("$.data.items[0].sourceType", is("SELF_REPORTED")));

        // 5. 授权护士录入医护待核记录（带 purpose + encounterId）-> 患者本人禁止修改医护录入项（403）
        MvcResult staffCreate = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-alg-staff-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "allergyType": "FOOD",
                                  "allergenName": "花生",
                                  "reaction": "喉头水肿",
                                  "severity": "SEVERE",
                                  "purpose": "NURSING",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status", is("PENDING")))
                .andExpect(jsonPath("$.data.version", is(3)))
                .andReturn();
        String staffAllergyId = objectMapper.readTree(staffCreate.getResponse().getContentAsString())
                .path("data").path("allergyId").asText();

        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + staffAllergyId)
                        .header("Authorization", selfToken)
                        .header("Idempotency-Key", "idem-alg-forbid-upd-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 3,
                                  "reaction": "试图篡改医护项"
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 6. 患者本人无权调用 ALG-03（复核）与 ALG-05（历史）
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", selfToken)
                        .header("Idempotency-Key", "idem-alg-pat-rev-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 3,
                                  "decision": "CONFIRMED",
                                  "allergyId": "%s"
                                }
                                """.formatted(selfAllergyId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies/history")
                        .header("Authorization", selfToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 7. 医护未带 purpose/业务依据查过敏史 -> 拒绝（400/403）
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", nurse))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
    }

    @Test
    @DisplayName("ALG-03/04/05 状态机 + 乐观锁 + NONE_KNOWN 安全红线与新报回落 UNKNOWN + 审计历史倒序")
    void doctorReviewStateMachineOptimisticLockAndAuditHistory() throws Exception {
        long patientId = 10001L;
        patientIdsToClean.add(patientId);
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        String nurse = tokenFor("2011", RoleCode.NURSE);
        String tag = UUID.randomUUID().toString().substring(0, 6);
        String encounterId = setupEncounter(admin, doctor, headNurse, "10001", tag);

        // 1. 医生新增一条 PENDING 过敏记录（version 0 -> 1）
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-add-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "allergyType": "DRUG",
                                  "allergenName": "青霉素",
                                  "reaction": "过敏性休克",
                                  "severity": "SEVERE",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.version", is(1)))
                .andReturn();
        String allergyId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("allergyId").asText();

        // 2. NURSE / ADMIN 不可复核 ALG-03（403）
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-sm-nrev-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 1,
                                  "decision": "CONFIRMED",
                                  "allergyId": "%s",
                                  "purpose": "NURSING",
                                  "encounterId": "%s"
                                }
                                """.formatted(allergyId, encounterId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 3. 存在 PENDING 项时，医生直接 decision=NONE_KNOWN 必须被拒绝 409/50005
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-none-block-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 1,
                                  "decision": "NONE_KNOWN",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 4. 医生复核 CONFIRMED -> allergyStatus=HAS_ALLERGY, version=2
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-conf-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 1,
                                  "decision": "CONFIRMED",
                                  "allergyId": "%s",
                                  "reason": "床旁核实阳性",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(allergyId, encounterId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andExpect(jsonPath("$.data.allergyStatus", is("HAS_ALLERGY")))
                .andExpect(jsonPath("$.data.status", is("CONFIRMED")))
                .andExpect(jsonPath("$.data.version", is(2)))
                .andExpect(jsonPath("$.data.reviewedAt", notNullValue()));

        // 5. 过期 version=1 再次提交 -> 409 / 50007 乐观锁冲突
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-stale-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 1,
                                  "decision": "PENDING",
                                  "allergyId": "%s",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(allergyId, encounterId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // 6. 已 CONFIRMED 项直接走 ALG-04 编辑 -> 409 / 50005（必须先由医生撤回复核）
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + allergyId)
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-edit-conf-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 2,
                                  "reaction": "直接改已确认项",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 7. 医生撤回复核 decision=PENDING -> CONFIRMED->PENDING, 无剩余确认项时 allergyStatus 恢复 UNKNOWN（version=3）
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-revoke-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 2,
                                  "decision": "PENDING",
                                  "allergyId": "%s",
                                  "reason": "需复核原报告",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(allergyId, encounterId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allergyStatus", is("UNKNOWN")))
                .andExpect(jsonPath("$.data.status", is("PENDING")))
                .andExpect(jsonPath("$.data.version", is(3)));

        // 8. 医生排除该项 decision=EXCLUDED（version=4，仍保持 UNKNOWN 不冒充 NONE_KNOWN）
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-excl-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 3,
                                  "decision": "EXCLUDED",
                                  "allergyId": "%s",
                                  "reason": "皮试阴性排除",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(allergyId, encounterId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allergyStatus", is("UNKNOWN")))
                .andExpect(jsonPath("$.data.status", is("EXCLUDED")))
                .andExpect(jsonPath("$.data.version", is(4)));

        // 9. 此时无 PENDING/CONFIRMED，医生确认 NONE_KNOWN 成功（version=5）
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-none-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 4,
                                  "decision": "NONE_KNOWN",
                                  "reason": "核实无已知过敏",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allergyStatus", is("NONE_KNOWN")))
                .andExpect(jsonPath("$.data.allergyId", nullValue()))
                .andExpect(jsonPath("$.data.status", nullValue()))
                .andExpect(jsonPath("$.data.version", is(5)));

        // 10. 关键铁律：NONE_KNOWN 后再新报 PENDING 记录 -> allergyStatus 必须恢复 UNKNOWN（version=6）
        mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sm-reopen-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "allergyType": "OTHER",
                                  "allergenName": "乳胶",
                                  "severity": "MILD",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.allergyStatus", is("UNKNOWN")))
                .andExpect(jsonPath("$.data.version", is(6)));

        // 11. ALG-05 审计历史：授权复核医生按 profileVersion 倒序分页查询（6 条事件：6..1）
        MvcResult historyRes = mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies/history")
                        .header("Authorization", doctor)
                        .param("purpose", "INPATIENT_RECORD")
                        .param("encounterId", encounterId)
                        .param("page", "1")
                        .param("size", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", is(6)))
                .andExpect(jsonPath("$.data.items[0].profileVersion", is(6)))
                .andExpect(jsonPath("$.data.items[5].profileVersion", is(1)))
                .andReturn();
        JsonNode firstEvent = objectMapper.readTree(historyRes.getResponse().getContentAsString())
                .path("data").path("items").get(0);
        assertThat(firstEvent.path("snapshot").isMissingNode()).isFalse();
    }

    @Test
    @DisplayName("SH-EMR-01 对李组内部过敏史接口 + 本地确认过敏即时联动住院医嘱 D-07 硬拦截")
    void internalShEmr01AndInpatientOrderSafetyLinkage() throws Exception {
        long patientId = 10001L;
        patientIdsToClean.add(patientId);
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE);
        String nurse = tokenFor("2011", RoleCode.NURSE);
        String liServiceNoScope = tokenFor("8801", RoleCode.ADMIN, Set.of());
        String liServiceWithScope = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.emr:read"));
        String tag = UUID.randomUUID().toString().substring(0, 6);
        String encounterId = setupEncounter(admin, doctor, headNurse, "10001", tag);

        // 1. 缺 scope 调 SH-EMR-01 -> 403/50003
        mockMvc.perform(get("/internal/shen/v1/patients/10001/allergies")
                        .header("Authorization", liServiceNoScope)
                        .param("purpose", "PHARMACY_REVIEW")
                        .param("registrationId", "REG-7001"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 2. 非法 purpose 或缺 registrationId -> 400/50001
        mockMvc.perform(get("/internal/shen/v1/patients/10001/allergies")
                        .header("Authorization", liServiceWithScope)
                        .param("purpose", "INVALID_PURPOSE")
                        .param("registrationId", "REG-7001"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        mockMvc.perform(get("/internal/shen/v1/patients/10001/allergies")
                        .header("Authorization", liServiceWithScope)
                        .param("purpose", "EXAM_DIAGNOSIS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 3. 在本地主域为患者 10001 录入并确认“阿莫西林”过敏（同时加一条未确认“海鲜”应不出现在 SH-EMR-01 items）
        MvcResult addAmox = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-li-amox-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "allergyType": "DRUG",
                                  "allergenName": "阿莫西林",
                                  "reaction": "荨麻疹",
                                  "severity": "MODERATE",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isCreated())
                .andReturn();
        String amoxId = objectMapper.readTree(addAmox.getResponse().getContentAsString())
                .path("data").path("allergyId").asText();

        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-li-conf-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "version": 1,
                                  "decision": "CONFIRMED",
                                  "allergyId": "%s",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(amoxId, encounterId)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-li-pend-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "allergyType": "FOOD",
                                  "allergenName": "海鲜",
                                  "severity": "MILD",
                                  "purpose": "INPATIENT_RECORD",
                                  "encounterId": "%s"
                                }
                                """.formatted(encounterId)))
                .andExpect(status().isCreated());

        // 4. SH-EMR-01 合法调用：返回 HAS_ALLERGY 与仅 CONFIRMED 项（逐字段对齐 li-shen 契约）
        mockMvc.perform(get("/internal/shen/v1/patients/10001/allergies")
                        .header("Authorization", liServiceWithScope)
                        .param("purpose", "PHARMACY_REVIEW")
                        .param("registrationId", "REG-7001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andExpect(jsonPath("$.data.allergyStatus", is("HAS_ALLERGY")))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].allergyId", is(amoxId)))
                .andExpect(jsonPath("$.data.items[0].allergyType", is("DRUG")))
                .andExpect(jsonPath("$.data.items[0].allergenName", is("阿莫西林")))
                .andExpect(jsonPath("$.data.items[0].reaction", is("荨麻疹")))
                .andExpect(jsonPath("$.data.items[0].severity", is("MODERATE")))
                .andExpect(jsonPath("$.data.items[0].status", is("CONFIRMED")));

        // 5. 关键联动：患者 10001 原桩为 NONE_KNOWN，现经本地表确认阿莫西林过敏 -> 开“阿莫西林胶囊”必须触发 D-07 硬拦截 409/50005
        MvcResult createOrd = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-li-ord-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "STAT",
                                  "source": "MANUAL",
                                  "startTime": "2026-12-21T08:00:00Z",
                                  "items": [
                                    {
                                      "itemType": "DRUG",
                                      "itemCode": "DRUG-AMOX",
                                      "itemName": "阿莫西林胶囊",
                                      "quantity": 1,
                                      "unitPrice": 18.00
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(createOrd.getResponse().getContentAsString())
                .path("data").path("orderId").asText();

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-li-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/verify")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-li-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("PAY-C04 关单幂等 + EXAM_ORDER/EXAM_FEE/LAB_FEE/sourceId 去重 + COM-18 契约 + Feign 移除 COM-13")
    void billingPayC04ExamOrderAndFeignContractVerification() {
        // 1. COM-18 verifySelf
        assertThat(patientPort.verifySelf("10001", "10001").isSelf()).isTrue();
        assertThat(patientPort.verifySelf("10001", "10002").isSelf()).isFalse();
        assertThatThrownBy(() -> patientPort.verifySelf("10004", "10004"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        // 2. CommonInternalFeignClient 必须存在 COM-18 verifySelf，且已彻底移除原余组 COM-13 getAllergies
        List<String> commonMethods = Arrays.stream(CommonInternalFeignClient.class.getDeclaredMethods())
                .map(Method::getName)
                .toList();
        assertThat(commonMethods).contains("verifySelf");
        assertThat(commonMethods).doesNotContain("getAllergies");

        // 3. PayInternalFeignClient 必须声明 PAY-C04 closePayOrder
        List<String> payMethods = Arrays.stream(PayInternalFeignClient.class.getDeclaredMethods())
                .map(Method::getName)
                .toList();
        assertThat(payMethods).contains("closePayOrder");

        // 4. PAY-C01 支持 EXAM_ORDER 与 EXAM_FEE / LAB_FEE，且同单内 sourceId 不得重复
        var examLine = new BillingPort.PaymentItem("9001", "EXAM_FEE", "胸部CT",
                new BigDecimal("260.00"), BigDecimal.ONE, new BigDecimal("260.00"));
        var labLine = new BillingPort.PaymentItem("9002", "LAB_FEE", "血常规",
                new BigDecimal("35.00"), BigDecimal.ONE, new BigDecimal("35.00"));

        assertThatThrownBy(() -> new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-DUP-1", "10001", "10001", "门诊检查费用",
                new BigDecimal("520.00"), List.of(examLine, examLine)
        )).isInstanceOf(DomainExceptions.ValidationException.class);

        var examReq = new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-W7A-001", "10001", "10001", "门诊检查费用",
                new BigDecimal("295.00"), List.of(examLine, labLine)
        );
        BillingPort.PayOrderView created = billingPort.createPayOrder(examReq);
        assertThat(created.bizType()).isEqualTo(BillingPort.BIZ_TYPE_EXAM_ORDER);
        assertThat(created.status()).isEqualTo("PENDING_PAYMENT");

        // 5. PAY-C04 关闭未付单 -> CLOSED，重复关闭幂等返回同一结果
        var closeReq = new BillingPort.ClosePayOrderRequest(
                created.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-W7A-001", BillingPort.CLOSE_REASON_EXAM_CANCEL
        );
        BillingPort.ClosePayOrderView closed1 = billingPort.closePayOrder(closeReq);
        BillingPort.ClosePayOrderView closed2 = billingPort.closePayOrder(closeReq);
        assertThat(closed1.status()).isEqualTo("CLOSED");
        assertThat(closed1.closedAt()).isNotNull();
        assertThat(closed2.closedAt()).isEqualTo(closed1.closedAt());
        assertThat(billingPort.queryPayOrder(created.payOrderNo()).status()).isEqualTo("CLOSED");

        // 6. 已支付订单不可走 PAY-C04 关闭（409/50005），应走 PAY-C03 退款（reasonCode=EXAM_CANCEL）
        var paidExamReq = new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-W7A-002", "10001", "10001", "门诊检查费用",
                new BigDecimal("260.00"), List.of(examLine)
        );
        BillingPort.PayOrderView paidOrder = billingPort.createPayOrder(paidExamReq);
        ((StubBillingPort) billingPort).markPaid(paidOrder.payOrderNo());

        var illegalClose = new BillingPort.ClosePayOrderRequest(
                paidOrder.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-W7A-002", BillingPort.CLOSE_REASON_EXAM_CANCEL
        );
        assertThatThrownBy(() -> billingPort.closePayOrder(illegalClose))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        BillingPort.RefundView refunded = billingPort.refundPayOrder(new BillingPort.RefundRequest(
                paidOrder.payOrderNo(), BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-W7A-002",
                BillingPort.REFUND_REASON_EXAM_CANCEL, "取消未执行检查"
        ));
        assertThat(refunded.status()).isEqualTo("SUCCESS");
    }
}
