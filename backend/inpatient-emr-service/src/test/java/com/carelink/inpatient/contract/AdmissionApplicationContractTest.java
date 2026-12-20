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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T2A 模块 A（A-01~A-03）住院申请创建、跨组联调红线与查询契约红灯测试（严禁 Grok 删改断言）：
 * 验证 COM-09/COM-07 医生与科室权限、COM-02 医保快照（未知存 null 禁填 SELF_PAY）及服务端 override 判定、
 * R035 挂号来源患者匹配校验（错配 403/50003）、急诊/院内无挂号单放行、7 角色 RBAC、幂等与分页查询。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AdmissionApplicationContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;

    private String tokenFor(String userId, RoleCode role, String departmentId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), departmentId, "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("A-01 权限、COM-09/COM-07 执业科室校验与 Idempotency-Key 幂等防重")
    void createApplicationRbacStaffCheckAndIdempotency() throws Exception {
        String doctorToken = tokenFor("2001", RoleCode.RESIDENT, "1001");
        String wrongDeptDoctorToken = tokenFor("2002", RoleCode.RESIDENT, "1002");
        String nurseToken = tokenFor("2010", RoleCode.HEAD_NURSE, "1001");
        String adminToken = tokenFor("9001", RoleCode.ADMIN, "1001");

        String validBody = """
                {
                  "patientId": "10001",
                  "sourceType": "OUTPATIENT",
                  "sourceRegistrationId": "50001",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "preliminaryDiagnosisCode": "I20.0",
                  "preliminaryDiagnosisName": "不稳定型心绞痛",
                  "admissionReason": "反复胸痛3天加重6小时，需住院进一步冠脉评估",
                  "priority": "URGENT",
                  "severity": "SERIOUS"
                }
                """;

        // 非医生角色（护士长、管理员）严禁开立住院申请 -> 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", nurseToken)
                        .header("Idempotency-Key", "idem-a01-nurse-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", adminToken)
                        .header("Idempotency-Key", "idem-a01-admin-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 缺少 Idempotency-Key -> 400 / 50001
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 医生 2002（仅授权 1002 科室）冒用 1001 执业科室 -> COM-07 拦截 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", wrongDeptDoctorToken)
                        .header("Idempotency-Key", "idem-a01-wrong-dept")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 正常创建返回 201 + ZYSQ 单号 + COM-09 映射 doctorId=3001 + 继承 COM-02 医保 EMPLOYEE_MI
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-a01-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.applyNo", startsWith("ZYSQ")))
                .andExpect(jsonPath("$.data.applicantDoctorId", is("3001")))
                .andExpect(jsonPath("$.data.sourceRegistrationId", is("50001")))
                .andExpect(jsonPath("$.data.insuranceType", is("EMPLOYEE_MI")))
                .andExpect(jsonPath("$.data.insuranceOverridden", is(false)))
                .andExpect(jsonPath("$.data.status", is("DRAFT")))
                .andExpect(jsonPath("$.data.version", is(0)))
                .andReturn();

        JsonNode createdData = objectMapper.readTree(created.getResponse().getContentAsString()).path("data");
        String applicationId = createdData.path("applicationId").asText();
        String applyNo = createdData.path("applyNo").asText();
        assertThat(applicationId).isNotBlank();

        // 同键同体重放返回同一 applicationId 与 applyNo
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-a01-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.applicationId", is(applicationId)))
                .andExpect(jsonPath("$.data.applyNo", is(applyNo)));

        // 同键异体返回 409 / 50008
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-a01-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody.replace("URGENT", "NORMAL")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // A-03 详情查询 + A-02 分页查询（total 为数字）
        mockMvc.perform(get("/api/inpatient/v1/admission-applications/" + applicationId)
                        .header("Authorization", nurseToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.applicationId", is(applicationId)))
                .andExpect(jsonPath("$.data.applyNo", is(applyNo)));

        mockMvc.perform(get("/api/inpatient/v1/admission-applications")
                        .param("patientId", "10001")
                        .param("status", "DRAFT")
                        .param("targetDepartmentId", "1001")
                        .param("page", "1")
                        .param("size", "20")
                        .header("Authorization", nurseToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.items[0].applicationId", is(applicationId)));

        // 查询不存在申请单返 404 / 50004
        mockMvc.perform(get("/api/inpatient/v1/admission-applications/999999999999")
                        .header("Authorization", nurseToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
    }

    @Test
    @DisplayName("A-01 医疗与联调红线：医保未知存 NULL 禁填 SELF_PAY、override 由服务端比对、R035 错配拒绝、急诊绿通无挂号单放行")
    void createApplicationMedicalSafetyAndRegistrationRules() throws Exception {
        String doctorToken = tokenFor("2001", RoleCode.ATTENDING, "1001");

        // 1. 门诊挂号单 50001 归属患者 10001，传入患者 10002 -> R035 拒绝 403 / 50003
        String mismatchRegBody = """
                {
                  "patientId": "10002",
                  "sourceType": "OUTPATIENT",
                  "sourceRegistrationId": "50001",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "门诊转住院挂号患者不匹配测试"
                }
                """;
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-a01-reg-mismatch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mismatchRegBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 2. 患者 10002（COM-02 医保为 null）+ 急诊绿色通道无挂号单 -> 放行 201，insuranceType 必须为 null（严禁默认 SELF_PAY）
        String emergencyUnknownInsuranceBody = """
                {
                  "patientId": "10002",
                  "sourceType": "EMERGENCY",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "急诊意识障碍待查，绿色通道先抢救后补资料",
                  "priority": "EMERGENCY",
                  "severity": "CRITICAL",
                  "greenChannel": true,
                  "missingInfoFlag": true
                }
                """;
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-a01-emer-unknown-mi")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(emergencyUnknownInsuranceBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.sourceType", is("EMERGENCY")))
                .andExpect(jsonPath("$.data.sourceRegistrationId", nullValue()))
                .andExpect(jsonPath("$.data.insuranceType", nullValue()))
                .andExpect(jsonPath("$.data.insuranceOverridden", is(false)))
                .andExpect(jsonPath("$.data.greenChannel", is(true)))
                .andExpect(jsonPath("$.data.missingInfoFlag", is(true)));

        // 3. 患者 10001（COM-02 为 EMPLOYEE_MI），前端传同值但误传 insuranceOverridden=true -> 服务端纠正为 false
        String sameInsuranceBody = """
                {
                  "patientId": "10001",
                  "sourceType": "INTERNAL",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "院内转入评估",
                  "insuranceType": "EMPLOYEE_MI",
                  "insuranceOverridden": true
                }
                """;
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-a01-same-mi")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sameInsuranceBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.insuranceType", is("EMPLOYEE_MI")))
                .andExpect(jsonPath("$.data.insuranceOverridden", is(false)));

        // 4. 患者 10001 人工改医保为 COMMERCIAL（即使前端传 false）-> 服务端判定 insuranceOverridden=true
        String changedInsuranceBody = """
                {
                  "patientId": "10001",
                  "sourceType": "INTERNAL",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "院内转入并切换商保结算",
                  "insuranceType": "COMMERCIAL",
                  "insuranceOverridden": false
                }
                """;
        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-a01-override-mi")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(changedInsuranceBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.insuranceType", is("COMMERCIAL")))
                .andExpect(jsonPath("$.data.insuranceOverridden", is(true)));
    }
}
