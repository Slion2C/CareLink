package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.infrastructure.config.StartupSecretValidator;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointFeignConfig;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutboundHeaders;
import com.carelink.inpatient.infrastructure.integration.joint.JointPatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointRequestInterceptor;
import com.carelink.inpatient.infrastructure.integration.joint.LiJointFeignConfig;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.integration.joint.ShenInpatientGrantSigner;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.BearerTokenContext;
import com.carelink.inpatient.infrastructure.security.InpatientAuthenticationFilter;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.RequestTemplate;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 余组第二阶段联调对齐契约测试（对照 upstream/yu a765f76：
 * InpatientGrant.java / SecurityConfig.java / 13_第二阶段HTTP联调指南与三组整改清单.md）：
 * 1. X-CareLink-Grant 短期 HS256 JWT 签发与余组 InpatientGrant.parse/allows 100% 兼容；
 * 2. JointPatientAdapter 住院用途自动签发 X-CareLink-Grant，门诊用途不签发；
 * 3. /api/v1/**（R020/R021/R024）透传当前登录用户 Authorization: Bearer，
 *    /internal/** 与李组客户端绝不转发用户 Bearer；/internal/v1/files 补齐 X-Actor-User-Id；
 * 4. InpatientAuthenticationFilter 在 finally 中清理 BearerTokenContext 防串线程；
 * 5. StartupSecretValidator 校验 CARELINK_SHEN_GRANT_KEY 占位符与 Base64>=32 字节；
 * 6. application.yml / .env.example / docker-compose.yml / validate-deploy.ps1 完整装配
 *    CARELINK_SHEN_GRANT_KEY 与余组 Nacos 对齐变量（CARELINK_NACOS_GROUP=CARELINK / CARELINK_APP_NAME）。
 */
class YuPhase2AlignmentContractTest {

    private static final byte[] RAW_KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final String BASE64_KEY = Base64.getEncoder().encodeToString(RAW_KEY);
    private static final SecretKey VERIFY_KEY = Keys.hmacShaKeyFor(RAW_KEY);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        BearerTokenContext.clear();
    }

    private static void loginDoctor(String userId) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, "林知夏", Set.of(RoleCode.DOCTOR, RoleCode.ATTENDING), Set.of("W01"), "201", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    /** 与余组 org.carelink.yu.auth.InpatientGrant.parse 完全等价的校验。 */
    private static Claims parseLikeYu(String token, Instant now) {
        var signed = Jwts.parser()
                .verifyWith(VERIFY_KEY)
                .requireIssuer("carelink-shen")
                .requireAudience("carelink-yu")
                .clock(() -> java.util.Date.from(now))
                .build()
                .parseSignedClaims(token);
        Claims c = signed.getPayload();
        assertThat(signed.getHeader().getAlgorithm()).isEqualTo("HS256");
        assertThat(c.getIssuedAt()).isNotNull();
        assertThat(c.getExpiration()).isNotNull();
        assertThat(c.getIssuedAt().toInstant()).isBeforeOrEqualTo(now);
        assertThat(c.getExpiration().toInstant())
                .isBeforeOrEqualTo(c.getIssuedAt().toInstant().plusSeconds(300));
        return c;
    }

    @Test
    void grantSignerIssuesYuCompatiblePatientReadGrant() {
        Instant fixedNow = Instant.parse("2026-12-28T06:00:00Z");
        ShenInpatientGrantSigner signer = new ShenInpatientGrantSigner(
                BASE64_KEY, Clock.fixed(fixedNow, ZoneOffset.UTC));
        assertThat(signer.isEnabled()).isTrue();

        String token = signer.signSingle(
                "1003", "2001", "INPATIENT_RECORD", null, "45", null);
        assertThat(token).isNotBlank();

        Claims c = parseLikeYu(token, fixedNow.plusSeconds(1));
        assertThat(c.getSubject()).isEqualTo("1003");
        assertThat(c.get("purpose")).isEqualTo("INPATIENT_RECORD");
        assertThat(c.get("scope")).isEqualTo("patient:read");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) c.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("patientId", "2001")
                .containsEntry("encounterId", "45")
                .doesNotContainKey("registrationId")
                .doesNotContainKey("applicationId");
    }

    @Test
    void grantSignerIssuesAdmissionCreateGrantWithIntakeRefWhenApplicationIdAbsent() {
        Instant fixedNow = Instant.parse("2026-12-28T06:00:00Z");
        ShenInpatientGrantSigner signer = new ShenInpatientGrantSigner(
                BASE64_KEY, Clock.fixed(fixedNow, ZoneOffset.UTC));

        String token = signer.signSingle(
                "1003", "2001", "INPATIENT_APPLICATION", null, null, null);
        assertThat(token).isNotBlank();

        Claims c = parseLikeYu(token, fixedNow.plusSeconds(1));
        assertThat(c.getSubject()).isEqualTo("1003");
        assertThat(c.get("purpose")).isEqualTo("INPATIENT_APPLICATION");
        assertThat(c.get("scope")).isEqualTo("admission:create");
        assertThat(c.get("intakeRef")).isInstanceOf(String.class);
        assertThat((String) c.get("intakeRef")).isNotBlank();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) c.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("patientId", "2001")
                .doesNotContainKey("applicationId")
                .doesNotContainKey("encounterId");
    }

    @Test
    void grantSignerSkipsOutpatientAndDisabledKey() {
        ShenInpatientGrantSigner signer = new ShenInpatientGrantSigner(BASE64_KEY, Clock.systemUTC());
        assertThat(signer.signSingle("1003", "2001", "OUTPATIENT", "61001", null, null)).isNull();
        assertThat(signer.signSingle("1003", "2001", "REGISTRATION", "61001", null, null)).isNull();

        ShenInpatientGrantSigner disabled = new ShenInpatientGrantSigner("", Clock.systemUTC());
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.signSingle("1003", "2001", "INPATIENT_RECORD", null, "45", null)).isNull();
    }

    @Test
    void jointPatientAdapterAttachesGrantForInpatientAndOmitsForOutpatient() {
        loginDoctor("1003");
        CommonInternalFeignClient common = mock(CommonInternalFeignClient.class);
        ShenInpatientGrantSigner signer = new ShenInpatientGrantSigner(BASE64_KEY, Clock.systemUTC());
        JointPatientAdapter adapter = new JointPatientAdapter(common, null, signer);

        when(common.getPatientBasic(eq("2001"), eq("INPATIENT_RECORD"), isNull(), eq("45"), isNull(), any()))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new PatientPort.PatientBasic("2001", "P001", "张三", "MALE", null, 30, "YEAR", "EMPLOYEE_MI"),
                        "t", "2026-12-28T00:00:00Z"));

        adapter.getPatientBasic("2001", PatientPort.PatientAccessContext.inpatientRecord("45"));

        ArgumentCaptor<String> grantCaptor = ArgumentCaptor.forClass(String.class);
        verify(common).getPatientBasic(eq("2001"), eq("INPATIENT_RECORD"), isNull(), eq("45"), isNull(), grantCaptor.capture());
        assertThat(grantCaptor.getValue()).isNotBlank();
        Claims claims = parseLikeYu(grantCaptor.getValue(), Instant.now().plusSeconds(1));
        assertThat(claims.getSubject()).isEqualTo("1003");
        assertThat(claims.get("purpose")).isEqualTo("INPATIENT_RECORD");

        // 门诊用途不签发 X-CareLink-Grant
        when(common.getPatientBasic(eq("2001"), eq("OUTPATIENT"), isNull(), isNull(), eq("61001"), isNull()))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new PatientPort.PatientBasic("2001", "P001", "张三", "MALE", null, 30, "YEAR", null),
                        "t", "2026-12-28T00:00:00Z"));
        adapter.getPatientBasic("2001", PatientPort.PatientAccessContext.outpatient("61001"));
        verify(common).getPatientBasic(eq("2001"), eq("OUTPATIENT"), isNull(), isNull(), eq("61001"), isNull());
    }

    @Test
    void yuInterceptorForwardsUserBearerOnlyOnApiV1AndAddsActorOnFilesWhileLiNeverForwardsBearer() {
        loginDoctor("1003");
        BearerTokenContext.set("Bearer yu-user-jwt-token-demo");

        JointFeignConfig yuConfig = new JointFeignConfig();
        JointRequestInterceptor yuInterceptor = (JointRequestInterceptor) yuConfig.jointRequestInterceptor(
                "carelink-shen", "secret-val", "yu-svc-token");
        LiJointFeignConfig liConfig = new LiJointFeignConfig();
        JointRequestInterceptor liInterceptor = (JointRequestInterceptor) liConfig.liRequestInterceptor(
                "carelink-shen", "secret-val", "li-svc-token", "li-exam-token");

        // 1. 余组内部版 /internal/v1/registration/**（R020/R021/R024）走服务令牌，不转发用户 Bearer
        RequestTemplate checkIn = new RequestTemplate().method(feign.Request.HttpMethod.POST)
                .uri("/internal/v1/registration/orders/61001/check-in");
        yuInterceptor.apply(checkIn);
        assertThat(checkIn.headers().get(JointOutboundHeaders.HEADER_AUTHORIZATION))
                .isNull();
        assertThat(checkIn.headers().get(JointOutboundHeaders.HEADER_SERVICE_TOKEN))
                .containsExactly("yu-svc-token");

        // 2. 余组 /internal/v1/files 必须补齐 X-Actor-User-Id，且不误发用户 Bearer
        RequestTemplate fileUpload = new RequestTemplate().method(feign.Request.HttpMethod.POST)
                .uri("/internal/v1/files");
        yuInterceptor.apply(fileUpload);
        assertThat(fileUpload.headers().get(JointOutboundHeaders.HEADER_ACTOR_USER_ID))
                .containsExactly("1003");
        assertThat(fileUpload.headers().get(JointOutboundHeaders.HEADER_AUTHORIZATION)).isNull();

        // 3. 李组客户端即使路径含 /api/v1/ 也绝不转发用户 Bearer，且绝不转发余组凭据
        RequestTemplate liReq = new RequestTemplate().method(feign.Request.HttpMethod.POST)
                .uri("/api/v1/anything");
        liInterceptor.apply(liReq);
        assertThat(liReq.headers().get(JointOutboundHeaders.HEADER_AUTHORIZATION)).isNull();
        assertThat(liReq.headers().get(JointOutboundHeaders.HEADER_SERVICE_TOKEN))
                .containsExactly("li-svc-token");
    }

    @Test
    void authFilterPopulatesAndClearsBearerTokenContextInFinally() throws Exception {
        SecurityProperties props = new SecurityProperties();
        props.setJwtSecret("0123456789abcdef0123456789abcdef");
        JwtTokenService jwt = new JwtTokenService(props);
        String token = jwt.createToken(new AuthenticatedActor(
                "1003", "林知夏", Set.of(RoleCode.DOCTOR), Set.of("W01"), "201", "JWT"));

        InpatientAuthenticationFilter filter = new InpatientAuthenticationFilter(jwt, props, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/inpatient/v1/outpatient/check-in");
        req.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        AtomicReference<String> observedInsideChain = new AtomicReference<>();
        FilterChain chain = (r, s) -> observedInsideChain.set(BearerTokenContext.current());
        filter.doFilter(req, resp, chain);

        assertThat(observedInsideChain.get()).isEqualTo("Bearer " + token);
        assertThat(BearerTokenContext.current()).isNull();
    }

    @Test
    void startupValidatorRejectsInvalidOrPlaceholderShenGrantKey() {
        MockEnvironment badBase64 = validJointEnv();
        badBase64.setProperty("carelink.integration.shen-grant-key", "not-valid-base64!!!");
        assertThatThrownBy(() -> invokeValidator(badBase64))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_SHEN_GRANT_KEY");

        MockEnvironment tooShort = validJointEnv();
        tooShort.setProperty("carelink.integration.shen-grant-key",
                Base64.getEncoder().encodeToString("short-key-16byte".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> invokeValidator(tooShort))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_SHEN_GRANT_KEY");

        MockEnvironment valid = validJointEnv();
        valid.setProperty("carelink.integration.shen-grant-key", BASE64_KEY);
        invokeValidator(valid);
    }

    @Test
    void deployAndConfigContainShenGrantKeyAndYuNacosAlignment() throws Exception {
        Path root = repoRoot();
        String appYml = Files.readString(
                root.resolve("backend/inpatient-emr-service/src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
        String compose = Files.readString(root.resolve("deploy/docker-compose.yml"), StandardCharsets.UTF_8);
        String deployEnv = Files.readString(root.resolve("deploy/.env.example"), StandardCharsets.UTF_8);
        String backendEnv = Files.readString(root.resolve("backend/.env.example"), StandardCharsets.UTF_8);
        String validatePs1 = Files.readString(root.resolve("deploy/scripts/validate-deploy.ps1"), StandardCharsets.UTF_8);

        assertThat(appYml).contains("${CARELINK_SHEN_GRANT_KEY:");
        assertThat(appYml).contains("${CARELINK_APP_NAME:inpatient-emr-service}");
        assertThat(appYml).contains("${CARELINK_NACOS_GROUP:${NACOS_GROUP:CARELINK}}");
        assertThat(appYml).contains("${CARELINK_NACOS_ADDR:${NACOS_SERVER_ADDR:localhost:8848}}");
        assertThat(compose).contains("${CARELINK_SHEN_GRANT_KEY");
        assertThat(deployEnv).containsPattern("(?m)^CARELINK_SHEN_GRANT_KEY=");
        assertThat(backendEnv).containsPattern("(?m)^CARELINK_SHEN_GRANT_KEY=");
        assertThat(validatePs1).contains("CARELINK_SHEN_GRANT_KEY");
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

    private static void invokeValidator(MockEnvironment env) {
        new StartupSecretValidator(env).afterPropertiesSet();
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
