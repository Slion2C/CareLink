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
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T2A 模块 A（A-04~A-07）住院申请状态机、乐观锁、护士站接收生成住院号与取消联动契约红灯测试（严禁 Grok 删改断言）：
 * 验证 DRAFT→SUBMITTED→ACCEPTED(生成 IP 住院号与 PRE_ADMISSION 记录) / REJECTED / CANCELLED 合法与非法迁移。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AdmissionApplicationStateMachineContractTest {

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

    private JsonNode createDraft(String doctorToken, String idemKey, String patientId, String sourceType, String sourceRegId) throws Exception {
        String regLine = sourceRegId == null ? "" : "\"sourceRegistrationId\": \"" + sourceRegId + "\",";
        String body = """
                {
                  "patientId": "%s",
                  "sourceType": "%s",
                  %s
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "preliminaryDiagnosisCode": "J18.9",
                  "preliminaryDiagnosisName": "社区获得性肺炎",
                  "admissionReason": "发热伴咳嗽5天，肺部渗出需住院抗感染治疗",
                  "priority": "NORMAL",
                  "severity": "STABLE"
                }
                """.formatted(patientId, sourceType, regLine);
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    @Test
    @DisplayName("A-04 提交与 A-05 护士站接收：严格校验版本/角色，生成唯一 IP 住院号与 PRE_ADMISSION 住院记录，且幂等重放不重复建单")
    void submitAndAcceptCreatesPreAdmissionEncounterWithIpNumber() throws Exception {
        String doctorToken = tokenFor("2001", RoleCode.RESIDENT, "1001");
        String headNurseToken = tokenFor("2010", RoleCode.HEAD_NURSE, "1001");
        String nurseToken = tokenFor("2011", RoleCode.NURSE, "1001");

        JsonNode draft = createDraft(doctorToken, "idem-sm-draft-1", "10002", "EMERGENCY", null);
        String appId = draft.path("applicationId").asText();

        // DRAFT 状态下直接调 A-05 接收 -> 非法迁移 409 / 50005
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-accept-draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // A-04 版本号不匹配 -> 乐观锁冲突 409 / 50007
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sm-submit-badver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 99}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // A-04 正常提交 DRAFT -> SUBMITTED
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sm-submit-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0, \"comment\": \"请尽快安排床位\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUBMITTED")))
                .andExpect(jsonPath("$.data.submittedAt", notNullValue()));

        // A-05 非 HEAD_NURSE（普通护士/住院医）拒绝 -> 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurseToken)
                        .header("Idempotency-Key", "idem-sm-accept-nurse-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sm-accept-doc-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // A-05 HEAD_NURSE 接收 -> 200 + IP 前缀住院号 + PRE_ADMISSION 住院记录
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-accept-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"triageNote\": \"急诊收治，待分床\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.applicationId", is(appId)))
                .andExpect(jsonPath("$.data.status", is("WAIT_BED")))
                .andExpect(jsonPath("$.data.inpatientNo", startsWith("IP")))
                .andExpect(jsonPath("$.data.encounterStatus", is("PRE_ADMISSION")))
                .andReturn();

        JsonNode accData = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        String encounterId = accData.path("encounterId").asText();
        String inpatientNo = accData.path("inpatientNo").asText();
        assertThat(encounterId).isNotBlank();

        // 核实数据库 inpatient_encounter 与 inpatient_application 强一致，且未知医保仍为 NULL
        Map<String, Object> encRow = jdbcTemplate.queryForMap(
                "SELECT id, inpatient_no, application_id, patient_id, status, insurance_type FROM inpatient_encounter WHERE id = ?",
                Long.parseLong(encounterId)
        );
        assertThat(encRow.get("inpatient_no")).isEqualTo(inpatientNo);
        assertThat(String.valueOf(encRow.get("application_id"))).isEqualTo(appId);
        assertThat(String.valueOf(encRow.get("patient_id"))).isEqualTo("10002");
        assertThat(encRow.get("status")).isEqualTo("PRE_ADMISSION");
        assertThat(encRow.get("insurance_type")).isNull();

        // A-05 同键重放必须返回同一 encounterId 与 inpatientNo，不可重复建单
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-accept-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"triageNote\": \"急诊收治，待分床\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.encounterId", is(encounterId)))
                .andExpect(jsonPath("$.data.inpatientNo", is(inpatientNo)));
    }

    @Test
    @DisplayName("A-06 拒收与 A-07 取消：仅 HEAD_NURSE 可拒收；ACCEPTED 取消同步作废 PRE_ADMISSION；ADMITTED 禁止取消")
    void rejectAndCancelStateTransitionsAndPreAdmissionCascade() throws Exception {
        String doctorToken = tokenFor("2001", RoleCode.RESIDENT, "1001");
        String headNurseToken = tokenFor("2010", RoleCode.HEAD_NURSE, "1001");

        // 场景 1：提交后拒收（A-06）
        JsonNode app1 = createDraft(doctorToken, "idem-sm-rej-draft", "10001", "OUTPATIENT", "50001");
        String app1Id = app1.path("applicationId").asText();
        MvcResult sub1 = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app1Id + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sm-rej-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk())
                .andReturn();
        long sub1Ver = objectMapper.readTree(sub1.getResponse().getContentAsString()).path("data").path("version").asLong();

        // 缺少 reason -> 400 / 50001
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app1Id + "/reject")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-rej-noreason")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"   \", \"version\": " + sub1Ver + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // expectedStatus 不匹配 -> 409 / 50005
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app1Id + "/reject")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-rej-badexp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"非本科收治指征\", \"version\": " + sub1Ver + ", \"expectedStatus\": \"DRAFT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 正常拒收 SUBMITTED -> REJECTED
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app1Id + "/reject")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-rej-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"不符合心内科收治标准\", \"version\": " + sub1Ver + ", \"expectedStatus\": \"SUBMITTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("REJECTED")));

        // 终态 REJECTED 禁止取消 -> 409 / 50005
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app1Id + "/cancel")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sm-rej-cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"尝试取消已拒收\", \"version\": " + (sub1Ver + 1) + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 场景 2：已接收（ACCEPTED）但未正式入院前取消 -> 同步将 PRE_ADMISSION 置 CANCELLED
        JsonNode app2 = createDraft(doctorToken, "idem-sm-can-draft", "10001", "INTERNAL", null);
        String app2Id = app2.path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app2Id + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sm-can-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult acc2 = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app2Id + "/accept")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-can-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String enc2Id = objectMapper.readTree(acc2.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        Integer app2Ver = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_application WHERE id = ?",
                Integer.class, Long.parseLong(app2Id)
        );

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app2Id + "/cancel")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-sm-can-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"患者临时放弃住院\", \"version\": " + app2Ver + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));

        String enc2Status = jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_encounter WHERE id = ?",
                String.class, Long.parseLong(enc2Id)
        );
        assertThat(enc2Status).isEqualTo("CANCELLED");

        // 场景 3：已正式入院（ADMITTED）硬拦截禁止取消 -> 409 / 50005
        JsonNode app3 = createDraft(doctorToken, "idem-sm-adm-draft", "10001", "INTERNAL", null);
        String app3Id = app3.path("applicationId").asText();
        jdbcTemplate.update("UPDATE inpatient_application SET status = 'ADMITTED' WHERE id = ?", Long.parseLong(app3Id));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + app3Id + "/cancel")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sm-adm-cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"误操作取消\", \"version\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }
}
