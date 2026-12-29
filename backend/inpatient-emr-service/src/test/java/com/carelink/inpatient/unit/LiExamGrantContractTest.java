package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiExamAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.LiExamGrantSigner;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 李组报告读取 Grant 契约：RS256 签发字段（aud/scope/sub/patientId/
 * registrationId/exp<=300s/kid）、公钥验签、过期与 aud/scope 不符拒绝、
 * 未配私钥/上下文缺失/权限无法确认时不签发降级、报告四接口带 Grant 头。
 */
class LiExamGrantContractTest {

    private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");
    private static KeyPair keyPair;
    private static String privateKeyPem;

    @BeforeAll
    static void generateKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        privateKeyPem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8))
                        .encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private LiExamGrantSigner signer() {
        return new LiExamGrantSigner(privateKeyPem, "test-kid-1",
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private LiExamPort.ExamReadContext context() {
        return LiExamPort.ExamReadContext.of("3001", "100060001", "60001")
                .withExamOrderId("7001").withExamRequestId("701");
    }

    private Claims parse(String token) {
        return Jwts.parser()
                .verifyWith((RSAPublicKey) keyPair.getPublic())
                .requireIssuer(LiExamGrantSigner.ISSUER)
                .requireAudience(LiExamGrantSigner.AUDIENCE)
                .clock(() -> Date.from(NOW.plusSeconds(10)))
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    @Test
    void signIssuesRs256GrantWithRequiredClaimsAndKid() {
        String token = signer().sign(context());
        assertThat(token).isNotBlank();

        var jws = Jwts.parser()
                .verifyWith((RSAPublicKey) keyPair.getPublic())
                .clock(() -> Date.from(NOW.plusSeconds(10)))
                .build()
                .parseSignedClaims(token);
        assertThat(jws.getHeader().getAlgorithm()).isEqualTo("RS256");
        assertThat(jws.getHeader().getKeyId()).isEqualTo("test-kid-1");

        Claims claims = parse(token);
        assertThat(claims.getIssuer()).isEqualTo("carelink-shen");
        assertThat(claims.getAudience()).containsExactly("carelink-li");
        assertThat(claims.getSubject()).isEqualTo("3001");
        assertThat(claims.get("scope", String.class)).isEqualTo("exam:read");
        // 李组口径：平铺 claims、无 items，ID 均为十进制字符串
        assertThat(claims.get("items")).isNull();
        assertThat(claims.get("patientId")).isInstanceOf(String.class);
        assertThat(claims.get("registrationId")).isInstanceOf(String.class);
        assertThat(LiExamGrantSigner.DEFAULT_KID).isEqualTo("shen-li-report-v1");
        assertThat(claims.get("patientId", String.class)).isEqualTo("100060001");
        assertThat(claims.get("registrationId", String.class)).isEqualTo("60001");
        assertThat(claims.get("examOrderId", String.class)).isEqualTo("7001");
        assertThat(claims.get("examRequestId", String.class)).isEqualTo("701");
        long ttl = claims.getExpiration().getTime() / 1000
                - claims.getIssuedAt().getTime() / 1000;
        assertThat(ttl).isPositive().isLessThanOrEqualTo(300);
    }

    @Test
    void privateKeyAcceptsBase64DerBase64PemAndEscapedPem() {
        String base64Der = Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
        String base64Pem = Base64.getEncoder()
                .encodeToString(privateKeyPem.getBytes(StandardCharsets.UTF_8));
        String escapedPem = privateKeyPem.replace("\n", "\\n");
        for (String configured : List.of(base64Der, base64Pem, escapedPem)) {
            LiExamGrantSigner signer = new LiExamGrantSigner(configured, "",
                    Clock.fixed(NOW, ZoneOffset.UTC));
            assertThat(signer.isEnabled()).isTrue();
            assertThat(signer.kid()).isEqualTo(LiExamGrantSigner.DEFAULT_KID);
            assertThat(parse(signer.sign(context())).getSubject()).isEqualTo("3001");
        }
    }

    @Test
    void expiredWrongAudienceAndWrongScopeAreRejected() {
        String token = signer().sign(context());

        assertThatThrownBy(() -> Jwts.parser()
                .verifyWith((RSAPublicKey) keyPair.getPublic())
                .clock(() -> Date.from(NOW.plusSeconds(301)))
                .build().parseSignedClaims(token))
                .isInstanceOf(ExpiredJwtException.class);

        assertThatThrownBy(() -> Jwts.parser()
                .verifyWith((RSAPublicKey) keyPair.getPublic())
                .requireAudience("carelink-yu")
                .clock(() -> Date.from(NOW.plusSeconds(10)))
                .build().parseSignedClaims(token))
                .isInstanceOf(IncorrectClaimException.class);

        assertThatThrownBy(() -> Jwts.parser()
                .verifyWith((RSAPublicKey) keyPair.getPublic())
                .require("scope", "exam:write")
                .clock(() -> Date.from(NOW.plusSeconds(10)))
                .build().parseSignedClaims(token))
                .isInstanceOf(IncorrectClaimException.class);
    }

    @Test
    void disabledOrIncompleteContextDoesNotSignAndInvalidKeyFailsFast() {
        assertThat(LiExamGrantSigner.disabled().sign(context())).isNull();
        assertThat(signer().sign(null)).isNull();
        assertThat(signer().sign(LiExamPort.ExamReadContext.of("", "100060001", "60001"))).isNull();
        assertThat(signer().sign(LiExamPort.ExamReadContext.of("3001", null, null))).isNull();

        assertThatThrownBy(() -> new LiExamGrantSigner("not-a-key!!!", "",
                Clock.fixed(NOW, ZoneOffset.UTC)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_LI_GRANT_PRIVATE_KEY");
        assertThatThrownBy(() -> LiExamGrantSigner.validateConfigured("aGVsbG8="))
                .isInstanceOf(IllegalStateException.class);
        LiExamGrantSigner.validateConfigured("");
        LiExamGrantSigner.validateConfigured(privateKeyPem);
    }

    @Test
    void weakRsaKeyIsRejected() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        String weak = Base64.getEncoder()
                .encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        assertThatThrownBy(() -> new LiExamGrantSigner(weak, "", Clock.fixed(NOW, ZoneOffset.UTC)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2048");
    }

    private void loginAs(String userId, RoleCode... roles) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(
                new AuthenticatedActor(userId, "tester", Set.of(roles), Set.of(), "10", "test")));
    }

    private LiInternalFeignClient mockLi() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        when(li.listExamReports(anyString(), org.mockito.ArgumentMatchers.<String>any()))
                .thenReturn(new RemoteEnvelope<>(200, "ok", List.of(), "t", "2026-12-28T12:00:00Z"));
        when(li.listLisResults(anyString(), org.mockito.ArgumentMatchers.<String>any()))
                .thenReturn(new RemoteEnvelope<>(200, "ok", List.of(), "t", "2026-12-28T12:00:00Z"));
        when(li.getExamRequestResult(anyString(), org.mockito.ArgumentMatchers.<String>any()))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new LiExamPort.LiExamRequestResult("701", "7001", "CHECK", "DONE",
                                "ok", null, null, false),
                        "t", "2026-12-28T12:00:00Z"));
        when(li.getDiagnosisAdvice(anyString(), org.mockito.ArgumentMatchers.<String>any()))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new LiExamPort.LiDiagnosisAdvice("1", "7001", "advice", "ev",
                                "UNKNOWN", "READY"),
                        "t", "2026-12-28T12:00:00Z"));
        return li;
    }

    @Test
    void reportInterfacesCarryGrantHeaderWhenAuthorized() {
        loginAs("3001", RoleCode.DOCTOR);
        LiInternalFeignClient li = mockLi();
        JointLiExamAdapter adapter = new JointLiExamAdapter(li, signer());

        adapter.listExamReports("60001", context());
        adapter.listLisResults("60001", context());
        adapter.getExamRequestResult("701", context());
        adapter.getDiagnosisAdvice("7001", context());

        ArgumentCaptor<String> grant = ArgumentCaptor.forClass(String.class);
        verify(li).listExamReports(eq("60001"), grant.capture());
        assertThat(parse(grant.getValue()).get("scope", String.class)).isEqualTo("exam:read");
        verify(li).listLisResults(eq("60001"), grant.capture());
        assertThat(parse(grant.getValue()).getSubject()).isEqualTo("3001");
        verify(li).getExamRequestResult(eq("701"), grant.capture());
        assertThat(parse(grant.getValue()).get("examRequestId", String.class)).isEqualTo("701");
        verify(li).getDiagnosisAdvice(eq("7001"), grant.capture());
        assertThat(parse(grant.getValue()).get("examOrderId", String.class)).isEqualTo("7001");
    }

    @Test
    void grantNotSignedWhenPermissionCannotBeConfirmed() {
        LiInternalFeignClient li = mockLi();
        JointLiExamAdapter adapter = new JointLiExamAdapter(li, signer());
        ArgumentCaptor<String> grant = ArgumentCaptor.forClass(String.class);

        // 无登录操作人
        adapter.listExamReports("60001", context());
        verify(li).listExamReports(eq("60001"), grant.capture());
        assertThat(grant.getValue()).isNull();

        // 患者角色无临床读取权
        loginAs("3001", RoleCode.PATIENT);
        adapter.listLisResults("60001", context());
        verify(li).listLisResults(eq("60001"), grant.capture());
        assertThat(grant.getValue()).isNull();

        // 操作人与上下文不一致
        loginAs("9999", RoleCode.DOCTOR);
        adapter.getExamRequestResult("701", context());
        verify(li).getExamRequestResult(eq("701"), grant.capture());
        assertThat(grant.getValue()).isNull();

        // 上下文挂号与请求参数不一致（防串患者）
        loginAs("3001", RoleCode.DOCTOR);
        adapter.listExamReports("60002", context());
        verify(li).listExamReports(eq("60002"), grant.capture());
        assertThat(grant.getValue()).isNull();

        // 只传 ID 的旧入口无上下文，不签发
        adapter.getDiagnosisAdvice("7001");
        verify(li).getDiagnosisAdvice(eq("7001"), grant.capture());
        assertThat(grant.getValue()).isNull();
    }

    @Test
    void configKeysAreWiredThroughYmlComposeAndEnvExamples() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("deploy/docker-compose.yml"))) {
            root = root.getParent();
        }
        assertThat(root).isNotNull();
        String appYml = Files.readString(root.resolve(
                "backend/inpatient-emr-service/src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
        assertThat(appYml).contains("${CARELINK_LI_GRANT_PRIVATE_KEY:");
        assertThat(appYml).contains("${CARELINK_LI_GRANT_KID:");
        String compose = Files.readString(root.resolve("deploy/docker-compose.yml"),
                StandardCharsets.UTF_8);
        assertThat(compose).contains("${CARELINK_LI_GRANT_PRIVATE_KEY");
        assertThat(compose).contains("${CARELINK_LI_GRANT_KID");
        for (String env : List.of("backend/.env.example", "deploy/.env.example")) {
            String content = Files.readString(root.resolve(env), StandardCharsets.UTF_8);
            assertThat(content).containsPattern("(?m)^CARELINK_LI_GRANT_PRIVATE_KEY=");
            assertThat(content).containsPattern("(?m)^CARELINK_LI_GRANT_KID=");
        }
        String validate = Files.readString(root.resolve("deploy/scripts/validate-deploy.ps1"),
                StandardCharsets.UTF_8);
        assertThat(validate).contains("CARELINK_LI_GRANT_PRIVATE_KEY");
        assertThat(validate).contains("CARELINK_LI_GRANT_KID");
    }
}
