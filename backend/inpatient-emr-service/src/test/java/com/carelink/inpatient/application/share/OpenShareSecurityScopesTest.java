package com.carelink.inpatient.application.share;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.InpatientAuthenticationFilter;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T6A 安全回归：JWT scopes 集合与 scope 空格/逗号串兼容、网关 X-Service-Scopes 解析。
 */
class OpenShareSecurityScopesTest {

    private static final String SECRET = "carelink-test-jwt-secret-key-at-least-32-bytes-long-2026";
    private static final Instant NOW = Instant.parse("2026-12-21T00:00:00Z");

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("JWT：scopes 非空写入 scopes claim，parseToken 兼容 scopes 集合与 scope 空格/逗号串")
    void jwtScopesAndScopeStringAreParsed() {
        JwtTokenService service = service();
        AuthenticatedActor actor = new AuthenticatedActor(
                "2001", "resident", Set.of(RoleCode.RESIDENT), Set.of("W01"), "1001", "JWT",
                Set.of("inpatient:read", "inpatient.bed:read"));
        String token = service.issueToken(actor, Duration.ofMinutes(30));
        assertThat(payloadJson(token)).contains("\"scopes\"");
        AuthenticatedActor parsed = service.parseToken(token);
        assertThat(parsed.scopes()).containsExactlyInAnyOrder("inpatient:read", "inpatient.bed:read");
        assertThat(parsed.hasScope("inpatient:read")).isTrue();
        assertThat(parsed.hasScope("inpatient.bed:read")).isTrue();
        assertThat(parsed.hasScope("inpatient.order:read")).isFalse();

        String legacyActorToken = service.issueToken(
                new AuthenticatedActor("2002", "resident2", Set.of(RoleCode.RESIDENT), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30));
        assertThat(payloadJson(legacyActorToken)).doesNotContain("\"scopes\"");
        assertThat(service.parseToken(legacyActorToken).scopes()).isEmpty();

        String scopeStringToken = Jwts.builder()
                .subject("2003")
                .claim("username", "attending")
                .claim("roles", List.of("ATTENDING"))
                .claim("wards", List.of("W01"))
                .claim("departmentId", "1001")
                .claim("scope", "inpatient:read inpatient.order:read,inpatient.emr:read")
                .issuedAt(Date.from(NOW))
                .expiration(Date.from(NOW.plusSeconds(1800)))
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), Jwts.SIG.HS256)
                .compact();
        AuthenticatedActor fromScopeString = service.parseToken(scopeStringToken);
        assertThat(fromScopeString.scopes()).containsExactlyInAnyOrder(
                "inpatient:read", "inpatient.order:read", "inpatient.emr:read");
        assertThat(fromScopeString.hasScope("inpatient.emr:read")).isTrue();
    }

    @Test
    @DisplayName("网关受信模式：X-Service-Scopes 支持逗号与空格分隔并写入 actor.scopes")
    void gatewayHeaderScopesAreNormalized() throws Exception {
        SecurityProperties properties = new SecurityProperties();
        properties.setJwtSecret(SECRET);
        properties.setTrustGatewayHeaders(true);
        properties.setGatewaySecret("test-gateway-secret-key");
        InpatientAuthenticationFilter filter = new InpatientAuthenticationFilter(
                service(), properties, new ObjectMapper());

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/open/inpatient/v1/wards/1/workload");
        request.addHeader(InpatientAuthenticationFilter.HEADER_GATEWAY_SECRET, "test-gateway-secret-key");
        request.addHeader(InpatientAuthenticationFilter.HEADER_USER_ID, "9001");
        request.addHeader(InpatientAuthenticationFilter.HEADER_USER_NAME, "svc_share");
        request.addHeader(InpatientAuthenticationFilter.HEADER_USER_ROLES, "ADMIN");
        request.addHeader(InpatientAuthenticationFilter.HEADER_USER_WARDS, "W01");
        request.addHeader(InpatientAuthenticationFilter.HEADER_USER_DEPARTMENT, "1001");
        request.addHeader(InpatientAuthenticationFilter.HEADER_SERVICE_SCOPES,
                "inpatient:read, inpatient.bed:read  inpatient.workload:read");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        Object principal = SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        assertThat(principal).isInstanceOf(AuthenticatedActor.class);
        AuthenticatedActor actor = (AuthenticatedActor) principal;
        assertThat(actor.authSource()).isEqualTo(InpatientAuthenticationFilter.AUTH_SOURCE_GATEWAY);
        assertThat(actor.scopes()).containsExactlyInAnyOrder(
                "inpatient:read", "inpatient.bed:read", "inpatient.workload:read");
        assertThat(actor.hasScope("inpatient:workload:read")).isFalse();

        SecurityContextHolder.clearContext();
        MockHttpServletRequest noScope = new MockHttpServletRequest("GET", "/open/inpatient/v1/inpatients/X/status");
        noScope.addHeader(InpatientAuthenticationFilter.HEADER_GATEWAY_SECRET, "test-gateway-secret-key");
        noScope.addHeader(InpatientAuthenticationFilter.HEADER_USER_ID, "9001");
        noScope.addHeader(InpatientAuthenticationFilter.HEADER_USER_ROLES, "ADMIN");
        filter.doFilter(noScope, new MockHttpServletResponse(), new MockFilterChain());
        AuthenticatedActor scopeEmpty = (AuthenticatedActor) SecurityContextHolder.getContext()
                .getAuthentication().getPrincipal();
        assertThat(scopeEmpty.scopes()).isEmpty();
        assertThat(scopeEmpty.hasScope("inpatient:read")).isFalse();
    }

    private static JwtTokenService service() {
        SecurityProperties properties = new SecurityProperties();
        properties.setJwtSecret(SECRET);
        return new JwtTokenService(Clock.fixed(NOW, ZoneOffset.UTC), properties);
    }

    private static String payloadJson(String token) {
        String[] parts = token.split("\\.");
        int pad = (4 - parts[1].length() % 4) % 4;
        byte[] decoded = Base64.getUrlDecoder().decode(parts[1] + "=".repeat(pad));
        return new String(decoded, StandardCharsets.UTF_8);
    }
}
