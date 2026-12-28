package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.config.StartupSecretValidator;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointYuUserProfileResolver;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.BearerTokenContext;
import com.carelink.inpatient.infrastructure.security.InpatientAuthenticationFilter;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.carelink.inpatient.infrastructure.security.YuJwtVerifier;
import com.carelink.inpatient.infrastructure.security.YuUserProfileResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 余组用户 JWT 兼容解析契约测试（对照 upstream/yu a765f76 JwtUtils.java + AuthController.java /api/v1/auth/me）：
 * 1. YuJwtVerifier 使用 Base64 解码的 CARELINK_YU_JWT_KEY 验签 HS256、校验 iss=carelink-yu、jti、exp；
 * 2. InpatientAuthenticationFilter 在 yuJwtEnabled=false 时维持既有行为（绝不调余组解析器）；
 *    在 yuJwtEnabled=true 时优先走沈组 JWT，不匹配再走余组 JWT + YuUserProfileResolver，
 *    并在请求链期间透传原始 Authorization Bearer 到 BearerTokenContext、finally 严格清理；
 * 3. JointYuUserProfileResolver 调用余组 GET /api/v1/auth/me 获取实时账号与角色、校验 ENABLED、
 *    为医护补齐科室/病区映射并按 token SHA-256 短期缓存；
 * 4. StartupSecretValidator 拒绝占位或非 Base64/<32B 的 CARELINK_YU_JWT_KEY；
 * 5. application.yml / .env.example / docker-compose.yml / validate-deploy.ps1 完整声明。
 */
class YuJwtAuthBridgeContractTest {

    private static final byte[] YU_RAW_KEY = "yu-jwt-signing-key-32-bytes-demo".getBytes(StandardCharsets.UTF_8);
    private static final String YU_BASE64_KEY = Base64.getEncoder().encodeToString(YU_RAW_KEY);
    private static final SecretKey YU_KEY = Keys.hmacShaKeyFor(YU_RAW_KEY);
    private static final Instant FIXED_NOW = Instant.parse("2026-12-28T07:00:00Z");

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        BearerTokenContext.clear();
    }

    private static String issueYuJwt(String userId, String jti, Instant issuedAt, Instant expiresAt, SecretKey key) {
        var builder = Jwts.builder()
                .issuer("carelink-yu")
                .subject(userId)
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt));
        if (jti != null) {
            builder.id(jti);
        }
        return builder.signWith(key, Jwts.SIG.HS256).compact();
    }

    @Test
    void yuJwtVerifierValidatesSignatureIssuerJtiAndExpiry() {
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        YuJwtVerifier verifier = new YuJwtVerifier(YU_BASE64_KEY, clock);
        assertThat(verifier.isLocalVerifyEnabled()).isTrue();

        String valid = issueYuJwt("1003", "sess-001", FIXED_NOW.minusSeconds(10), FIXED_NOW.plusSeconds(3600), YU_KEY);
        YuJwtVerifier.VerifiedYuToken parsed = verifier.verify(valid);
        assertThat(parsed.userId()).isEqualTo("1003");
        assertThat(parsed.sessionId()).isEqualTo("sess-001");
        assertThat(parsed.expiresAt()).isEqualTo(FIXED_NOW.plusSeconds(3600));

        // 缺少 jti 必须拒绝
        String noJti = issueYuJwt("1003", null, FIXED_NOW.minusSeconds(10), FIXED_NOW.plusSeconds(3600), YU_KEY);
        assertThatThrownBy(() -> verifier.verify(noJti))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);

        // 过期必须拒绝
        String expired = issueYuJwt("1003", "sess-002", FIXED_NOW.minusSeconds(120), FIXED_NOW.minusSeconds(5), YU_KEY);
        assertThatThrownBy(() -> verifier.verify(expired))
                .isInstanceOf(InpatientException.class);

        // 错签名必须拒绝
        SecretKey otherKey = Keys.hmacShaKeyFor("another-wrong-key-32-bytes-12345".getBytes(StandardCharsets.UTF_8));
        String wrongSig = issueYuJwt("1003", "sess-003", FIXED_NOW.minusSeconds(10), FIXED_NOW.plusSeconds(3600), otherKey);
        assertThatThrownBy(() -> verifier.verify(wrongSig))
                .isInstanceOf(InpatientException.class);

        // 未配置密钥时 isLocalVerifyEnabled=false
        YuJwtVerifier noKey = new YuJwtVerifier("", clock);
        assertThat(noKey.isLocalVerifyEnabled()).isFalse();
    }

    @Test
    void filterUsesYuBridgeOnlyWhenEnabledAndClearsBearerContextInFinally() throws Exception {
        SecurityProperties props = new SecurityProperties();
        props.setJwtSecret("shen-local-secret-32-bytes-12345");
        props.setYuJwtEnabled(true);
        props.setYuJwtKey(YU_BASE64_KEY);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        JwtTokenService shenJwt = new JwtTokenService(clock, props);
        YuJwtVerifier yuVerifier = new YuJwtVerifier(YU_BASE64_KEY, clock);
        YuUserProfileResolver resolver = mock(YuUserProfileResolver.class);

        String yuToken = issueYuJwt("1003", "sess-1003", FIXED_NOW.minusSeconds(10), FIXED_NOW.plusSeconds(3600), YU_KEY);
        AuthenticatedActor yuActor = new AuthenticatedActor(
                "1003", "林知夏", Set.of(RoleCode.DOCTOR, RoleCode.ATTENDING),
                Set.of("2137070603226611713"), "201",
                YuUserProfileResolver.AUTH_SOURCE_YU_JWT, Set.of(), WorkstationMode.OUTPATIENT);
        when(resolver.resolve("Bearer " + yuToken, "1003", FIXED_NOW.plusSeconds(3600), WorkstationMode.OUTPATIENT))
                .thenReturn(yuActor);

        InpatientAuthenticationFilter filter = new InpatientAuthenticationFilter(
                shenJwt, props, new ObjectMapper(), "", yuVerifier, resolver);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/inpatient/v1/outpatient/check-in");
        req.addHeader("Authorization", "Bearer " + yuToken);
        req.addHeader("X-User-Workstation", "OUTPATIENT");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        AtomicReference<AuthenticatedActor> observedActor = new AtomicReference<>();
        AtomicReference<String> observedBearer = new AtomicReference<>();
        FilterChain chain = (r, s) -> {
            observedActor.set(ActorContext.currentActor().orElse(null));
            observedBearer.set(BearerTokenContext.current());
        };
        filter.doFilter(req, resp, chain);

        assertThat(resp.getStatus()).isEqualTo(200);
        assertThat(observedActor.get()).isNotNull();
        assertThat(observedActor.get().userId()).isEqualTo("1003");
        assertThat(observedActor.get().authSource()).isEqualTo(YuUserProfileResolver.AUTH_SOURCE_YU_JWT);
        assertThat(observedActor.get().roles()).containsExactlyInAnyOrder(RoleCode.DOCTOR, RoleCode.ATTENDING);
        assertThat(observedBearer.get()).isEqualTo("Bearer " + yuToken);
        assertThat(BearerTokenContext.current()).isNull();

        // 伪造余组 JWT 在本地验签即拦截 401，不穿透调用远端 resolver
        SecretKey forgedKey = Keys.hmacShaKeyFor("forged-key-32-bytes-000000000000".getBytes(StandardCharsets.UTF_8));
        String forged = issueYuJwt("1003", "sess-bad", FIXED_NOW.minusSeconds(10), FIXED_NOW.plusSeconds(3600), forgedKey);
        MockHttpServletRequest badReq = new MockHttpServletRequest("GET", "/api/inpatient/v1/emr");
        badReq.addHeader("Authorization", "Bearer " + forged);
        MockHttpServletResponse badResp = new MockHttpServletResponse();
        filter.doFilter(badReq, badResp, (r, s) -> {
            throw new AssertionError("伪造令牌不得进入下游");
        });
        assertThat(badResp.getStatus()).isEqualTo(401);
        verify(resolver, times(1)).resolve(anyString(), any(), any(), any());
    }

    @Test
    void filterRejectsYuJwtWhenBridgeDisabled() throws Exception {
        SecurityProperties props = new SecurityProperties();
        props.setJwtSecret("shen-local-secret-32-bytes-12345");
        props.setYuJwtEnabled(false);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        JwtTokenService shenJwt = new JwtTokenService(clock, props);
        YuUserProfileResolver resolver = mock(YuUserProfileResolver.class);

        String yuToken = issueYuJwt("1003", "sess-off", FIXED_NOW.minusSeconds(10), FIXED_NOW.plusSeconds(3600), YU_KEY);
        InpatientAuthenticationFilter filter = new InpatientAuthenticationFilter(
                shenJwt, props, new ObjectMapper(), "", new YuJwtVerifier(YU_BASE64_KEY, clock), resolver);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/inpatient/v1/emr");
        req.addHeader("Authorization", "Bearer " + yuToken);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(req, resp, (r, s) -> {
            throw new AssertionError("开关关闭时余组 JWT 不得放行");
        });
        assertThat(resp.getStatus()).isEqualTo(401);
        verify(resolver, never()).resolve(anyString(), any(), any(), any());
    }

    @Test
    void jointYuUserProfileResolverFetchesMeMapsDeptWardsAndCachesByTokenHash() {
        CommonInternalFeignClient common = mock(CommonInternalFeignClient.class);
        StaffPort staffPort = mock(StaffPort.class);
        WardRepository wardRepository = mock(WardRepository.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        when(common.getAuthMe("Bearer yu-live-token-1"))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new CommonInternalFeignClient.YuAuthAccount(
                                "1003", "demo_doctor", "林知夏", "ENABLED",
                                List.of("DOCTOR", "ATTENDING")),
                        "t", "2026-12-28T07:00:00Z"));
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("1003", "3001", "林知夏", "201", "普通内科"));
        WardEntity ward = new WardEntity();
        ward.setId(5001L);
        ward.setDepartmentId(201L);
        ward.setStatus("ACTIVE");
        when(wardRepository.selectList(null)).thenReturn(List.of(ward));

        JointYuUserProfileResolver resolver = new JointYuUserProfileResolver(
                common, staffPort, wardRepository, clock, 30L);

        AuthenticatedActor first = resolver.resolve(
                "Bearer yu-live-token-1", "1003", FIXED_NOW.plusSeconds(600), null);
        AuthenticatedActor second = resolver.resolve(
                "Bearer yu-live-token-1", "1003", FIXED_NOW.plusSeconds(600), WorkstationMode.OUTPATIENT);

        assertThat(first.userId()).isEqualTo("1003");
        assertThat(first.username()).isEqualTo("林知夏");
        assertThat(first.roles()).containsExactlyInAnyOrder(RoleCode.DOCTOR, RoleCode.ATTENDING);
        assertThat(first.departmentId()).isEqualTo("201");
        assertThat(first.wardIds()).containsExactly("5001");
        assertThat(first.authSource()).isEqualTo(YuUserProfileResolver.AUTH_SOURCE_YU_JWT);
        assertThat(second.workstation()).isEqualTo(WorkstationMode.OUTPATIENT);
        // 第二次命中短期缓存，不重复调用 /api/v1/auth/me
        verify(common, times(1)).getAuthMe("Bearer yu-live-token-1");

        // 余组真实 COM-08（DoctorUserMapping）仅返回 doctorId + status（不含 departmentId）时，
        // 必须自动回查 COM-07 getDoctor(doctorId, null) 读取主科室 departmentId 并映射病区！
        when(common.getAuthMe("Bearer yu-live-token-2"))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new CommonInternalFeignClient.YuAuthAccount(
                                "1004", "demo_surgeon", "宋怀川", "ENABLED",
                                List.of("DOCTOR", "CHIEF")),
                        "t", "2026-12-28T07:00:00Z"));
        when(staffPort.getDoctorByUser("1004"))
                .thenReturn(new StaffPort.DoctorIdentity("3002", "ENABLED"));
        when(staffPort.getDoctor("3002", null))
                .thenReturn(new StaffPort.DoctorBrief(
                        "3002", "宋怀川", "主任医师", "ENABLED",
                        List.of(new StaffPort.DoctorDepartment("201", "普通内科", true, true))));
        AuthenticatedActor fallbackDoc = resolver.resolve(
                "Bearer yu-live-token-2", "1004", FIXED_NOW.plusSeconds(600), null);
        assertThat(fallbackDoc.departmentId()).isEqualTo("201");
        assertThat(fallbackDoc.wardIds()).containsExactly("5001");

        // DISABLED 账号必须拒绝 401
        when(common.getAuthMe("Bearer yu-disabled-token"))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new CommonInternalFeignClient.YuAuthAccount(
                                "1009", "disabled_u", "停用", "DISABLED", List.of("DOCTOR")),
                        "t", "2026-12-28T07:00:00Z"));
        assertThatThrownBy(() -> resolver.resolve("Bearer yu-disabled-token", "1009", null, null))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
    }

    @Test
    void startupValidatorChecksYuJwtKeyAndDeployFilesDeclareVars() throws Exception {
        MockEnvironment bad = validJointEnv();
        bad.setProperty("carelink.security.yu-jwt-key", "invalid-base64!!!");
        assertThatThrownBy(() -> new StartupSecretValidator(bad).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_YU_JWT_KEY");

        MockEnvironment shortKey = validJointEnv();
        shortKey.setProperty("carelink.security.yu-jwt-key",
                Base64.getEncoder().encodeToString("too-short-16byte".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> new StartupSecretValidator(shortKey).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_YU_JWT_KEY");

        MockEnvironment ok = validJointEnv();
        ok.setProperty("carelink.security.yu-jwt-enabled", "true");
        ok.setProperty("carelink.security.yu-jwt-key", YU_BASE64_KEY);
        new StartupSecretValidator(ok).afterPropertiesSet();

        Path root = repoRoot();
        String appYml = Files.readString(
                root.resolve("backend/inpatient-emr-service/src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
        String compose = Files.readString(root.resolve("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String deployEnv = Files.readString(root.resolve("deploy/.env.example"), StandardCharsets.UTF_8);
        String backendEnv = Files.readString(root.resolve("backend/.env.example"), StandardCharsets.UTF_8);
        String validatePs1 = Files.readString(root.resolve("deploy/scripts/validate-deploy.ps1"), StandardCharsets.UTF_8);

        for (String key : List.of("CARELINK_YU_JWT_ENABLED", "CARELINK_YU_JWT_KEY")) {
            assertThat(appYml).contains("${" + key + ":");
            assertThat(compose).contains("${" + key);
            assertThat(deployEnv).containsPattern("(?m)^" + key + "=");
            assertThat(backendEnv).containsPattern("(?m)^" + key + "=");
            assertThat(validatePs1).contains(key);
        }
    }

    private static MockEnvironment validJointEnv() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("joint");
        env.setProperty("carelink.integration.mode", "joint");
        env.setProperty("carelink.integration.internal-service-secret", "real-internal-secret-value-2026");
        env.setProperty("carelink.integration.yu-service-token", "real-yu-service-token-value-2026");
        env.setProperty("carelink.integration.service-token-actor-enabled", "true");
        env.setProperty("carelink.integration.yu-inbound-token", "real-yu-inbound-token-value-2026");
        env.setProperty("carelink.integration.li-inbound-token", "real-li-inbound-token-value-2026");
        env.setProperty("carelink.common-base-url", "http://100.64.0.10:8081");
        env.setProperty("carelink.registration-base-url", "http://100.64.0.10:8081");
        env.setProperty("carelink.pay-base-url", "http://100.64.0.10:8081");
        env.setProperty("carelink.ai-base-url", "http://100.64.0.10:8081");
        env.setProperty("carelink.li-base-url", "http://100.64.0.20:8081");
        return env;
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("deploy/docker-compose.yml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("未定位到仓库根");
    }
}
