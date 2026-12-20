package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.interfaces.rest.ApiResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Set;

import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T1A 认证与 7 角色 RBAC / 病区范围契约红灯测试（严禁 Grok 删改断言）：
 * 验证 JWT 鉴权、可信网关头防伪造、7 角色权限隔离与病区数据范围校验。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(AuthContextAndRbacContractTest.SecurityProbeController.class)
class AuthContextAndRbacContractTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @RestController
    @RequestMapping("/api/inpatient/v1/security-probe")
    static class SecurityProbeController {

        @GetMapping("/me")
        public ApiResponse<AuthenticatedActor> me() {
            return ApiResponse.ok(ActorContext.requireActor(), TraceContext.currentTraceId());
        }

        @PostMapping("/emr-sign")
        public ApiResponse<String> signEmr() {
            ActorContext.requireCanSignEmr();
            return ApiResponse.ok("SIGNED", TraceContext.currentTraceId());
        }

        @GetMapping("/wards/{wardId}/data")
        public ApiResponse<String> wardData(@PathVariable String wardId) {
            ActorContext.requireWardAccess(wardId);
            return ApiResponse.ok("WARD-" + wardId, TraceContext.currentTraceId());
        }
    }

    @Test
    @DisplayName("有效 JWT 应解析 userId、7 角色与病区范围并放行受保护接口")
    void validJwtShouldAuthenticateActor() throws Exception {
        String token = jwtTokenService.issueToken(
                new AuthenticatedActor("10001", "attending_zhang", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT"),
                Duration.ofMinutes(30)
        );

        mockMvc.perform(get("/api/inpatient/v1/security-probe/me")
                        .header("Authorization", "Bearer " + token)
                        .header(TraceContext.HEADER_REQUEST_ID, "tr-jwt-001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.userId", is("10001")))
                .andExpect(jsonPath("$.data.username", is("attending_zhang")))
                .andExpect(jsonPath("$.traceId", is("tr-jwt-001")));
    }

    @Test
    @DisplayName("篡改或过期的 JWT 必须返回 HTTP 401 与业务码 50002")
    void invalidOrExpiredJwtShouldReturn50002() throws Exception {
        String expired = jwtTokenService.issueToken(
                new AuthenticatedActor("10001", "attending_zhang", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT"),
                Duration.ofSeconds(-10)
        );

        mockMvc.perform(get("/api/inpatient/v1/security-probe/me")
                        .header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is(ErrorCode.UNAUTHORIZED.getCode())))
                .andExpect(jsonPath("$.data", nullValue()));

        mockMvc.perform(get("/api/inpatient/v1/security-probe/me")
                        .header("Authorization", "Bearer invalid.jwt.token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is(ErrorCode.UNAUTHORIZED.getCode())));
    }

    @Test
    @DisplayName("浏览器自报 X-User-Id / X-User-Roles 缺少有效网关签名时必须拒绝（HTTP 401 / 50002）")
    void forgedGatewayHeadersWithoutValidSecretMustBeRejected() throws Exception {
        mockMvc.perform(get("/api/inpatient/v1/security-probe/me")
                        .header("X-User-Id", "99999")
                        .header("X-User-Roles", "CHIEF"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is(ErrorCode.UNAUTHORIZED.getCode())));
    }

    @Test
    @DisplayName("携带有效网关共享密钥头时应信任网关解析出的身份上下文")
    void trustedGatewayHeadersWithValidSecretShouldAuthenticate() throws Exception {
        mockMvc.perform(get("/api/inpatient/v1/security-probe/me")
                        .header("X-Gateway-Secret", "test-gateway-secret-key")
                        .header("X-User-Id", "20001")
                        .header("X-User-Name", "nurse_li")
                        .header("X-User-Roles", "HEAD_NURSE")
                        .header("X-User-Wards", "W01,W02")
                        .header("X-User-Department", "D01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.userId", is("20001")))
                .andExpect(jsonPath("$.data.authSource", is("GATEWAY")));
    }

    @Test
    @DisplayName("ADMIN 无临床签字权（403/50003），ATTENDING 与 CHIEF 可签字")
    void adminCannotSignEmrWhileAttendingCan() throws Exception {
        String adminToken = jwtTokenService.issueToken(
                new AuthenticatedActor("10002", "sys_admin", Set.of(RoleCode.ADMIN), Set.of(), null, "JWT"),
                Duration.ofMinutes(30)
        );
        String attendingToken = jwtTokenService.issueToken(
                new AuthenticatedActor("10001", "attending_zhang", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT"),
                Duration.ofMinutes(30)
        );

        mockMvc.perform(post("/api/inpatient/v1/security-probe/emr-sign")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/security-probe/emr-sign")
                        .header("Authorization", "Bearer " + attendingToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data", is("SIGNED")));
    }

    @Test
    @DisplayName("病区数据范围校验：跨病区护士访问被拒（403/50003），QC_OFFICER 全病区可读")
    void wardScopeMustBlockCrossWardNurseAndAllowQcOfficer() throws Exception {
        String nurseW01 = jwtTokenService.issueToken(
                new AuthenticatedActor("30001", "nurse_w1", Set.of(RoleCode.NURSE), Set.of("W01"), "D01", "JWT"),
                Duration.ofMinutes(30)
        );
        String qcOfficer = jwtTokenService.issueToken(
                new AuthenticatedActor("40001", "qc_wang", Set.of(RoleCode.QC_OFFICER), Set.of(), null, "JWT"),
                Duration.ofMinutes(30)
        );

        mockMvc.perform(get("/api/inpatient/v1/security-probe/wards/W01/data")
                        .header("Authorization", "Bearer " + nurseW01))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", is("WARD-W01")));

        mockMvc.perform(get("/api/inpatient/v1/security-probe/wards/W02/data")
                        .header("Authorization", "Bearer " + nurseW01))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/security-probe/wards/W02/data")
                        .header("Authorization", "Bearer " + qcOfficer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", is("WARD-W02")));
    }
}
