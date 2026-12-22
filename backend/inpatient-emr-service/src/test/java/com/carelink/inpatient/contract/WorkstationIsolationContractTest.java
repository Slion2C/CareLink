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
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 门诊医生站与住院工作站双入口登录及全链路隔离红灯契约测试（严禁编码实现方删改断言）：
 * 1. 同一医生可分别从门诊医生站（OUTPATIENT，无住院 wardIds）与住院工作站（INPATIENT）登录；非医生禁登门诊医生站；
 * 2. OUTPATIENT 会话严禁访问任何住院专属端点、住院病历、住院过敏用途或住院 AI 工具（403/50003），但门诊全链路放行；
 * 3. INPATIENT 会话严禁访问门诊专属端点、门诊病历或门诊过敏用途（403/50003），但住院全链路放行；
 * 4. 不携带 workstation claim 的标准联调 JWT 保持 100% 向下兼容；非法网关 workstation 头返回 401/50002。
 */
@SpringBootTest(properties = "carelink.security.demo-auth-enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class WorkstationIsolationContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;

    private String issueDemoToken(String role, String workstation) throws Exception {
        String body = workstation == null
                ? "{\"role\":\"" + role + "\"}"
                : "{\"role\":\"" + role + "\",\"workstation\":\"" + workstation + "\"}";
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        return "Bearer " + data.path("token").asText();
    }

    @Test
    @DisplayName("同一医生可分别以 OUTPATIENT/INPATIENT 登录；门诊登录清空 wardIds 且拒绝非医生角色；省略 workstation 向下兼容")
    void demoAuthShouldSupportDualWorkstationsForSameDoctorAndRejectNonDoctorsForOutpatient() throws Exception {
        // 1. 同一主治医师账号登录门诊医生站：wardIds 必须为空，workstation=OUTPATIENT
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ATTENDING\",\"workstation\":\"OUTPATIENT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.userId", is("90003")))
                .andExpect(jsonPath("$.data.workstation", is("OUTPATIENT")))
                .andExpect(jsonPath("$.data.wardIds", empty()))
                .andExpect(jsonPath("$.data.departmentId", is("1001")));

        // 2. 同一主治医师账号登录住院工作站：保留 W01 病区，workstation=INPATIENT
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ATTENDING\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.userId", is("90003")))
                .andExpect(jsonPath("$.data.workstation", is("INPATIENT")))
                .andExpect(jsonPath("$.data.wardIds", hasItem("W01")));

        // 3. 兼容旧调用：省略 workstation 时正常签发且 workstation 为 null
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"RESIDENT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.workstation", nullValue()));

        // 4. 非医生角色严禁登录门诊医生站
        for (String deniedRole : new String[]{"NURSE", "HEAD_NURSE", "QC_OFFICER", "ADMIN", "PATIENT"}) {
            mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"role\":\"" + deniedRole + "\",\"workstation\":\"OUTPATIENT\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        }

        // 5. PATIENT 严禁登录住院工作站；非法工作站名返回 400/50001
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"PATIENT\",\"workstation\":\"INPATIENT\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ATTENDING\",\"workstation\":\"EMERGENCY_UNKNOWN\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
    }

    @Test
    @DisplayName("OUTPATIENT 会话彻底拦截住院专属端点与住院 AI 写工具（403/50003），但放行门诊全链路")
    void outpatientWorkstationMustBlockInpatientEndpointsAndAllowOutpatientEndpoints() throws Exception {
        String outpatientDoctor = issueDemoToken("ATTENDING", "OUTPATIENT");

        // 1. 门诊医生会话访问任何住院专属或管理配置端点，必须统一拦截 403 / 50003
        String[] blockedGetPaths = {
                "/api/inpatient/v1/encounters",
                "/api/inpatient/v1/admission-applications",
                "/api/inpatient/v1/wards",
                "/api/inpatient/v1/bed-availability",
                "/api/inpatient/v1/orders/1",
                "/api/inpatient/v1/wards/W01/critical-values",
                "/api/inpatient/v1/wards/W01/handover-report?shiftCode=DAY",
                "/api/inpatient/v1/config/room-types"
        };
        for (String path : blockedGetPaths) {
            mockMvc.perform(get(path).header("Authorization", outpatientDoctor))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }

        // 写模板、护理执行、住院 AI 意图、住院 AI 写工具必须被拦截 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", outpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-op-tpl-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/nursing-tasks/1/start")
                        .header("Authorization", outpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-op-nt-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/encounters/1/ai/intents")
                        .header("Authorization", outpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-op-ai-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/bed_allocate:execute")
                        .header("Authorization", outpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-op-tool-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"encounterId\":\"1\",\"args\":{}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 2. 门诊全链路只读与查模板必须正常放行（200）
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));

        mockMvc.perform(get("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));

        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .param("purpose", "OUTPATIENT")
                        .param("registrationId", "60001")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));

        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/emr-records")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));

        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));
    }

    @Test
    @DisplayName("INPATIENT 会话拦截门诊专属端点，且双轨共享病历与过敏史用途执行实体级双向隔离")
    void inpatientAndOutpatientMustEnforceEntityLevelIsolationOnSharedEmrAndAllergy() throws Exception {
        String admin = issueDemoToken("ADMIN", "INPATIENT");
        String inpatientDoctor = issueDemoToken("ATTENDING", "INPATIENT");
        String outpatientDoctor = issueDemoToken("ATTENDING", "OUTPATIENT");
        String headNurse = issueDemoToken("HEAD_NURSE", "INPATIENT");

        // 1. 住院会话被禁止访问门诊专属路径
        for (String path : new String[]{
                "/api/inpatient/v1/outpatient-visits/call-queue",
                "/api/inpatient/v1/outpatient-visits/60001/emr-records",
                "/api/inpatient/v1/outpatient-visits/60001/prescriptions",
                "/api/inpatient/v1/exam-orders/1",
                "/api/inpatient/v1/prescriptions/1"
        }) {
            mockMvc.perform(get(path).header("Authorization", inpatientDoctor))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }

        // 住院会话可正常访问住院端点与模板查询
        mockMvc.perform(get("/api/inpatient/v1/encounters").header("Authorization", inpatientDoctor))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/wards").header("Authorization", inpatientDoctor))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/config/emr-templates").header("Authorization", inpatientDoctor))
                .andExpect(status().isOk());

        // 2. 过敏史用途双向隔离：OUTPATIENT 禁传 purpose=INPATIENT；INPATIENT 禁传 purpose=OUTPATIENT
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .param("purpose", "INPATIENT")
                        .param("encounterId", "1")
                        .header("Authorization", outpatientDoctor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .param("purpose", "OUTPATIENT")
                        .param("registrationId", "60001")
                        .header("Authorization", inpatientDoctor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 3. 创建一条真实住院病历与一条真实门诊病历，验证跨工作站访问 /emr-records/{recordId} 全部 403/50003
        MvcResult opTplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ws-tpl-op")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_WS_OUTPATIENT",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "name": "工作站测试门诊初诊模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections":[{"code":"chiefComplaint","title":"主诉","required":true}]},
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String opTemplateId = objectMapper.readTree(opTplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();

        MvcResult ipTplRes = mockMvc.perform(post("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-ws-tpl-ip")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "TPL_WS_INPATIENT",
                                  "recordType": "ADMISSION",
                                  "name": "工作站测试入院记录模板",
                                  "templateVersion": "1.0",
                                  "sectionSchema": {"sections":[{"code":"chiefComplaint","title":"主诉","required":true}]},
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String ipTemplateId = objectMapper.readTree(ipTplRes.getResponse().getContentAsString()).path("data").path("templateId").asText();

        // 门诊医生站建门诊病历
        MvcResult opRecRes = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/emr-records")
                        .header("Authorization", outpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-rec-op")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateId": "%s",
                                  "recordType": "OUTPATIENT_INITIAL",
                                  "title": "门诊初诊病历",
                                  "recordDate": "2026-12-22",
                                  "creationSource": "MANUAL",
                                  "patientId": "10001"
                                }
                                """.formatted(opTemplateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String opRecordId = objectMapper.readTree(opRecRes.getResponse().getContentAsString()).path("data").path("recordId").asText();
        assertThat(opRecordId).isNotBlank();

        // 住院工作站建住院记录 + 住院病历
        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", inpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-app")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "工作站隔离测试入院"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", inpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-app-submit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        MvcResult acceptRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-ws-app-accept")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(acceptRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();

        MvcResult ipRecRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", inpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-rec-ip")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "templateId": "%s",
                                  "recordType": "ADMISSION",
                                  "title": "住院入院病历",
                                  "recordDate": "2026-12-22",
                                  "creationSource": "MANUAL"
                                }
                                """.formatted(ipTemplateId)))
                .andExpect(status().isCreated())
                .andReturn();
        String ipRecordId = objectMapper.readTree(ipRecRes.getResponse().getContentAsString()).path("data").path("recordId").asText();

        // 本站访问各自病历放行，跨站访问直接 403/50003
        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + opRecordId).header("Authorization", outpatientDoctor))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + ipRecordId).header("Authorization", inpatientDoctor))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + ipRecordId).header("Authorization", outpatientDoctor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/emr-records/" + opRecordId).header("Authorization", inpatientDoctor))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 门诊医生站调用 emr_archive 工具时，传住院 encounterId 或住院 recordId 必须 403/50003
        mockMvc.perform(post("/internal/inpatient/v1/ai/tools/emr_archive:execute")
                        .header("Authorization", outpatientDoctor)
                        .header("Idempotency-Key", "idem-ws-op-archive-ip")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "encounterId": "%s",
                                  "args": {"recordId": "%s", "versionId": "1", "archiveType": "PDF"}
                                }
                                """.formatted(encounterId, ipRecordId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("不带 workstation 的标准联调 JWT 完全向下兼容；网关 X-User-Workstation 生效且非法值 401/50002")
    void unscopedJwtRemainsCompatibleAndGatewayWorkstationHeaderEnforced() throws Exception {
        // 标准 6 参构造不含 workstation（兼容余组统一认证标准 JWT 与既有单测）
        String legacyJwt = "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor("90003", "demo_attending", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
        mockMvc.perform(get("/api/inpatient/v1/encounters").header("Authorization", legacyJwt))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue").header("Authorization", legacyJwt))
                .andExpect(status().isOk());

        // 网关头声明 OUTPATIENT 时同样阻断住院端点
        mockMvc.perform(get("/api/inpatient/v1/encounters")
                        .header("X-Gateway-Secret", "test-gateway-secret-key")
                        .header("X-User-Id", "90003")
                        .header("X-User-Name", "demo_attending")
                        .header("X-User-Roles", "ATTENDING")
                        .header("X-User-Department", "1001")
                        .header("X-User-Workstation", "OUTPATIENT"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 非法网关 workstation 头返回 401/50002
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("X-Gateway-Secret", "test-gateway-secret-key")
                        .header("X-User-Id", "90003")
                        .header("X-User-Name", "demo_attending")
                        .header("X-User-Roles", "ATTENDING")
                        .header("X-User-Workstation", "BAD_PORTAL"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is(ErrorCode.UNAUTHORIZED.getCode())));
    }
}
