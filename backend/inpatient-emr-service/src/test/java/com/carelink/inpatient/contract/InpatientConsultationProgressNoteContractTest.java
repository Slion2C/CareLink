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
 * AGY 住院问诊病情变化记录契约测试：
 * 住院问诊不要求既往史，AI 生成前置校验按轨道区分：
 * - 住院（INPATIENT）：必填病情变化(chiefComplaint)、病情变化经过(presentIllness)、目前诊断(initialDiagnosis)，
 *   既往史(pastHistory) 不要求；
 * - 门诊（OUTPATIENT）：保持主诉/现病史/既往史/初步诊断四项必填（由既有 ConsultationAiGenerationAndToolsContractTest 锁定）。
 * 严禁编码实现方删改断言。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class InpatientConsultationProgressNoteContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String tokenFor(String userId, RoleCode role, Set<String> wardIds, String departmentId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wardIds, departmentId, "JWT"),
                Duration.ofMinutes(30));
    }

    private String[] createAdmittedEncounter(String adminToken, String tag) throws Exception {
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-prog-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeCode\":\"RT_PROG_" + tag + "\",\"typeName\":\"双人间\",\"bedCount\":2,\"dailyFee\":100.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String rtId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-prog-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardCode\":\"W-PROG-" + tag + "\",\"wardName\":\"病情变化测试病区\",\"departmentId\":\"1001\",\"genderPolicy\":\"MIXED\",\"isolationSupported\":false,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-prog-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rooms\":[{\"roomNo\":\"401\",\"roomTypeId\":\"" + rtId + "\",\"floorNo\":\"4F\",\"genderRestriction\":\"MIXED\",\"isolationLevel\":\"NONE\",\"beds\":[{\"bedCode\":\"401-01\",\"bedType\":\"STANDARD\",\"status\":\"AVAILABLE\"}]}]}"))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = '401-01'", Long.class, Long.parseLong(wardId));

        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardId), "1001");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, Set.of(wardId), "1001");

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-prog-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientId\":\"10001\",\"sourceType\":\"INTERNAL\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"住院病情变化测试\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-prog-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-prog-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-prog-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-prog-docassign-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\":\"3001\",\"role\":\"RESIDENT\",\"source\":\"MANUAL\"}"))
                .andExpect(status().isCreated());

        return new String[]{encounterId, wardId};
    }

    @Test
    @DisplayName("住院病情变化记录：免既往史保存与 AI 生成，缺病情变化经过/目前诊断仍 422/50009")
    void inpatientProgressNoteSavesAndGeneratesWithoutPastHistory() throws Exception {
        String admin = tokenFor("9001", RoleCode.ADMIN, Set.of(), "1001");
        long nonce = System.nanoTime();
        String tag = Long.toString(Math.abs(nonce % 1000000));
        String tplCode = "TPL_INP_PROG_" + tag;

        MvcResult tplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-prog-tpl-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "recordType": "WARD_ROUND",
                                  "name": "住院查房病程模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "病情变化", "required": true},
                                      {"code": "presentIllness", "title": "病情变化经过", "required": true},
                                      {"code": "physicalExam", "title": "生命体征与体格检查", "required": false},
                                      {"code": "initialDiagnosis", "title": "目前诊断", "required": true}
                                    ]
                                  },
                                  "defaultContent": {
                                    "sections": [
                                      {"code": "chiefComplaint", "title": "病情变化", "content": "", "fields": {}},
                                      {"code": "presentIllness", "title": "病情变化经过", "content": "", "fields": {}},
                                      {"code": "physicalExam", "title": "生命体征与体格检查", "content": "", "fields": {}},
                                      {"code": "initialDiagnosis", "title": "目前诊断", "content": "", "fields": {}}
                                    ]
                                  },
                                  "status": "ACTIVE"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(objectMapper.readTree(tplRes.getResponse().getContentAsString()).path("data").path("templateId").asText()).isNotBlank();

        String[] admitted = createAdmittedEncounter(admin, tag);
        String encounterId = admitted[0];
        String wardId = admitted[1];
        String resident = tokenFor("2001", RoleCode.RESIDENT, Set.of(wardId), "1001");

        // 1. 保存住院病情变化记录：不填既往史也可保存成功，pastHistory 保持 null
        MvcResult save1 = mockMvc.perform(put("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-prog-save-1-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chiefComplaint\":\"今日咳嗽较前加重\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.emrCategory", is("INPATIENT")))
                .andExpect(jsonPath("$.data.chiefComplaint", is("今日咳嗽较前加重")))
                .andExpect(jsonPath("$.data.pastHistory", nullValue()))
                .andReturn();
        String consultationId = objectMapper.readTree(save1.getResponse().getContentAsString())
                .path("data").path("consultationId").asText();

        // 2. 缺病情变化经过/目前诊断发起 AI 生成 -> 422/50009
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-prog-gen-incomplete-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "WARD_ROUND",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-23"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code", is(ErrorCode.AI_OUTPUT_INVALID.getCode())));
        Integer gensBefore = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_ai_generation WHERE consultation_id = ?",
                Integer.class, Long.parseLong(consultationId));
        assertThat(gensBefore).isZero();

        // 3. 补齐病情变化经过、体格检查、目前诊断与处理计划（仍不填既往史）-> 保存成功
        mockMvc.perform(put("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-prog-save-2-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "chiefComplaint": "今日咳嗽较前加重",
                                  "presentIllness": "活动后气促，夜间不能平卧，较昨日加重",
                                  "physicalExam": "T 36.8℃，P 96次/分，BP 138/86mmHg，双肺底可闻及湿啰音",
                                  "initialDiagnosis": "心功能不全待排",
                                  "note": "加用呋塞米20mg静推，记24小时出入量，明日复查电解质",
                                  "version": 0
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pastHistory", nullValue()))
                .andExpect(jsonPath("$.data.initialDiagnosis", is("心功能不全待排")))
                .andExpect(jsonPath("$.data.version", is(1)));

        // 4. 住院病情变化三项已齐、既往史为空 -> 可发起 AI 生成 202
        mockMvc.perform(post("/api/inpatient/v1/consultations/" + consultationId + "/ai/emr-generations")
                        .header("Authorization", resident)
                        .header("Idempotency-Key", "idem-prog-gen-ok-" + nonce)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "recordType": "WARD_ROUND",
                                  "templateCode": "%s",
                                  "recordDate": "2026-12-23"
                                }
                                """.formatted(tplCode)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.generationId", notNullValue()))
                .andExpect(jsonPath("$.data.consultationId", is(consultationId)));

        // M-03 读取仍返回住院问诊数据
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/consultation")
                        .header("Authorization", resident))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.chiefComplaint", is("今日咳嗽较前加重")))
                .andExpect(jsonPath("$.data.pastHistory", nullValue()));
    }
}
