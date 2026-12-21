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
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T4D 模块 M（M-01~M-04）医生问病门诊/住院双轨读取与保存、唯一性、乐观锁、幂等与 7 角色权限红线契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class ConsultationLifecycleContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String tokenFor(String userId, RoleCode role, Set<String> wardIds, String departmentId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wardIds, departmentId, "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("M-01~M-02 门诊问病：空读取 data=null、接诊医生暂存与乐观锁更新、幂等防重、非接诊医生/护士/管理员 403、已结束挂号 409")
    void outpatientConsultationCrudIdempotencyVersionAndGuards() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.RESIDENT, Set.of("W01"), "1001"); // 挂号 50001 接诊医生 3001
        String doc3002 = tokenFor("2002", RoleCode.RESIDENT, Set.of("W01"), "1002"); // 非接诊医生
        String nurse = tokenFor("2011", RoleCode.NURSE, Set.of("W01"), "1001");
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(), "1001");

        // 1. M-01 首次读取不存在返回 200 且 data = null
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data", nullValue()));

        // 2. 权限红线：非接诊医生 / 护士 / 管理员写操作一律 403/50003
        String draftBody = """
                {
                  "chiefComplaint": "反复活动后胸闷3天"
                }
                """;
        for (String forbidden : new String[]{doc3002, nurse, admin}) {
            mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                            .header("Authorization", forbidden)
                            .header("Idempotency-Key", "idem-m02-forbid-" + System.nanoTime())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(draftBody))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }

        // 3. 已结束挂号（50099 CANCELLED）不可开始新问诊 -> 409/50005
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50099/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-m02-closed-reg")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 4. M-02 首次暂存（仅必填主诉）-> 200, SAVED, WZ 前缀问诊号, version=0
        MvcResult createRes = mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-m02-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.consultationId", notNullValue()))
                .andExpect(jsonPath("$.data.emrCategory", is("OUTPATIENT")))
                .andExpect(jsonPath("$.data.registrationId", is("50001")))
                .andExpect(jsonPath("$.data.encounterId", nullValue()))
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andExpect(jsonPath("$.data.doctorId", is("3001")))
                .andExpect(jsonPath("$.data.status", is("SAVED")))
                .andExpect(jsonPath("$.data.version", is(0)))
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data");
        String consultationId = created.path("consultationId").asText();
        assertThat(created.path("consultationNo").asText()).startsWith("WZ");

        // 幂等重放原结果
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-m02-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.consultationId", is(consultationId)));

        // 同键异体 -> 409/50008
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-m02-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\": \"修改后的不同主诉\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // 5. 乐观锁更新：错版本 -> 409/50007
        String updateBody = """
                {
                  "chiefComplaint": "反复活动后胸闷3天加重6小时",
                  "presentIllness": "患者3天前快步走后出现胸骨后闷痛，休息数分钟缓解。",
                  "pastHistory": "高血压病史5年，规律服药",
                  "physicalExam": "T 36.5℃，P 78次/分，BP 132/82mmHg，双肺呼吸音清。",
                  "initialDiagnosis": "不稳定型心绞痛",
                  "note": "建议完善心电图及心肌酶",
                  "version": 99
                }
                """;
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-m02-stale-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // 正确版本更新 -> version=1，同一条记录不重复插入
        mockMvc.perform(put("/api/inpatient/v1/outpatient-visits/50001/consultation")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-m02-update-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody.replace("\"version\": 99", "\"version\": 0")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.consultationId", is(consultationId)))
                .andExpect(jsonPath("$.data.version", is(1)))
                .andExpect(jsonPath("$.data.initialDiagnosis", is("不稳定型心绞痛")));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM consultation_record WHERE registration_id = 50001", Integer.class);
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("M-03~M-04 住院问病：仅责任医生可写、无责任关系医生与护士长 403、保存与读取返回 INPATIENT")
    void inpatientConsultationResponsibilityGuardAndSave() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(), "1001");
        String doc3001 = tokenFor("2001", RoleCode.RESIDENT, Set.of("W01"), "1001");
        String doc3002 = tokenFor("2002", RoleCode.RESIDENT, Set.of("W01"), "1002");

        // 建病区与在院记录并分配责任医生 3001
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-m03-rt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeCode\":\"RT_M03\",\"typeName\":\"双人间\",\"bedCount\":2,\"dailyFee\":100.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String rtId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-m03-ward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardCode\":\"W-M03\",\"wardName\":\"心内问病病区\",\"departmentId\":\"1001\",\"genderPolicy\":\"MIXED\",\"isolationSupported\":false,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-m03-lay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rooms\":[{\"roomNo\":\"401\",\"roomTypeId\":\"" + rtId + "\",\"floorNo\":\"4F\",\"genderRestriction\":\"MIXED\",\"isolationLevel\":\"NONE\",\"beds\":[{\"bedCode\":\"401-01\",\"bedType\":\"STANDARD\",\"status\":\"AVAILABLE\"}]}]}"))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject("SELECT id FROM bed WHERE ward_id = ? AND bed_no = '401-01'", Long.class, Long.parseLong(wardId));

        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardId), "1001");
        String unrelatedDoc = tokenFor("2002", RoleCode.RESIDENT, Set.of(wardId), "1002");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardId), "1001");

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m03-app")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientId\":\"10001\",\"sourceType\":\"INTERNAL\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"住院问病测试\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m03-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-m03-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-m03-admit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());

        // 分配责任医生 3001
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-m03-docassign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\":\"3001\",\"role\":\"RESIDENT\",\"source\":\"MANUAL\"}"))
                .andExpect(status().isCreated());

        // 1. M-03 首次查询返回 null
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", nullValue()));

        // 2. 无责任关系医生与护士长写 M-04 -> 403/50003
        String body = """
                {
                  "chiefComplaint": "阵发性心悸2天",
                  "presentIllness": "患者2天前无明显诱因出现心悸伴乏力。",
                  "pastHistory": "无",
                  "initialDiagnosis": "心律失常待查"
                }
                """;
        for (String forbidden : new String[]{unrelatedDoc, headNurse}) {
            mockMvc.perform(put("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                            .header("Authorization", forbidden)
                            .header("Idempotency-Key", "idem-m04-forbid-" + System.nanoTime())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }

        // 3. 责任医生保存成功 -> INPATIENT, SAVED
        mockMvc.perform(put("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-m04-save-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.emrCategory", is("INPATIENT")))
                .andExpect(jsonPath("$.data.encounterId", is(encounterId)))
                .andExpect(jsonPath("$.data.doctorId", is("3001")))
                .andExpect(jsonPath("$.data.status", is("SAVED")));

        // M-03 读取返回保存内容
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.chiefComplaint", is("阵发性心悸2天")));
    }
}
