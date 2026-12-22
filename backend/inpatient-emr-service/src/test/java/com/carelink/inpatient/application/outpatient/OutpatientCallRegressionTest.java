package com.carelink.inpatient.application.outpatient;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;

import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientCallRegressionTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private OutpatientPort outpatientPort;

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    @BeforeEach
    void resetQueue() {
        if (outpatientPort instanceof StubOutpatientPort stub) {
            stub.resetQueueForDate(today());
        }
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role),
                        Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30));
    }

    @Test
    @DisplayName("N 系列端点校验医生角色/档案、日期格式、Body 日期与幂等异体")
    void outpatientCallEndpointValidationAndBodyDateIdempotency() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String noProfile = token("9999", RoleCode.RESIDENT);
        String date = today().toString();

        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", doctor)
                        .param("visitDate", "2026/12/21"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", noProfile))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/check-in")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "reg-chk-60001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CHECKED_IN")));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "reg-next-body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visitDate\":\"" + date + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationId", is("60001")));
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "reg-next-body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visitDate\":\"" + date + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationId", is("60001")));
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "reg-next-body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visitDate\":\"2026-12-20\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/skip")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "reg-skip-no-body"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SKIPPED")))
                .andExpect(jsonPath("$.data.skipReason", nullValue()));
    }
}
