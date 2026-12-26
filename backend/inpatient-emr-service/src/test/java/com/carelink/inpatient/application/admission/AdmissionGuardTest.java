package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Set;

import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 非申请医生不能提交或取消。创建重放不得再次调用跨组端口。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AdmissionGuardTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;

    @SpyBean private StubStaffPort staffPort;
    @SpyBean private StubPatientPort patientPort;
    @SpyBean private StubOutpatientPort outpatientPort;

    @BeforeEach
    void resetPortCalls() {
        clearInvocations(staffPort, patientPort, outpatientPort);
    }

    @Test
    @DisplayName("非申请医生且非同科室上级调用 A-04/A-07 返回 403/50003")
    void outsiderCannotSubmitOrCancel() throws Exception {
        String owner = token("2001", RoleCode.RESIDENT);
        String residentOther = token("2002", RoleCode.RESIDENT);
        String attendingOtherDept = token("2002", RoleCode.ATTENDING);
        long appId = create(owner, "idem-t2a-own-draft");

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", residentOther)
                        .header("Idempotency-Key", "idem-t2a-own-sub-res")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", attendingOtherDept)
                        .header("Idempotency-Key", "idem-t2a-own-sub-att")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/cancel")
                        .header("Authorization", residentOther)
                        .header("Idempotency-Key", "idem-t2a-own-can")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"越权取消\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("没有医生档案的临床角色调用 A-01、A-04、A-07 返回 403/50003")
    void clinicalRoleWithoutDoctorProfileIsForbidden() throws Exception {
        String owner = token("2001", RoleCode.RESIDENT);
        String noDoctor = token("2099", RoleCode.RESIDENT);
        long appId = create(owner, "idem-t2a2-nodoctor-draft");
        String body = """
                {
                  "patientId": "10002",
                  "sourceType": "INTERNAL",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "T2A2 无医生档案"
                }
                """;

        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", noDoctor)
                        .header("Idempotency-Key", "idem-t2a2-nodoctor-a01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", noDoctor)
                        .header("Idempotency-Key", "idem-t2a2-nodoctor-a04")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/cancel")
                        .header("Authorization", noDoctor)
                        .header("Idempotency-Key", "idem-t2a2-nodoctor-a07")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"无档案取消\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("A-01 同键重放不重复调用 StaffPort、PatientPort、OutpatientPort")
    void createReplayDoesNotCallExternalPortsAgain() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        String body = """
                {
                  "patientId": "10001",
                  "sourceType": "OUTPATIENT",
                  "sourceRegistrationId": "50001",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "T2A 幂等重放不重复调用外部端口"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2a-replay-a01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2a-replay-a01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.applicationId", is(applicationId)));

        verify(staffPort, times(1)).getDoctorByUser("2001");
        verify(staffPort, times(1)).getDoctor("3001", "1001");
        // 首次创建含校验 1 次 + 响应补科室展示名 1 次；同键重放不再新增（总计仍为 2）
        verify(staffPort, times(2)).getDepartment("1001");
        verify(patientPort, times(1)).getPatientBasic(eq("10001"), any(PatientPort.PatientAccessContext.class));
        verify(outpatientPort, times(1)).getRegistrationSummary("50001", "10001");
    }

    private long create(String doctor, String key) throws Exception {
        String body = """
                {
                  "patientId": "10002",
                  "sourceType": "INTERNAL",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "T2A 归属校验"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }
}
