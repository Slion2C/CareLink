package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");
    private static final String SECRET_32 = "carelink-test-jwt-secret-key-at-least-32-bytes-long-2026";
    private static final String SECRET_64 = "k".repeat(64);

    @Test
    void issuedTokenUsesHs256EvenWhenSecretIs64Bytes() {
        JwtTokenService service = service(SECRET_64);
        String token = service.issueToken(actor(), Duration.ofMinutes(30));

        assertThat(headerJson(token)).contains("\"alg\":\"HS256\"");
        assertThat(service.parseToken(token).userId()).isEqualTo("10001");
    }

    @Test
    void rejectsUnexpectedAlgorithmsMissingSubjectExpiryAndTampering() {
        JwtTokenService service = service(SECRET_32);
        AuthenticatedActor actor = actor();

        assertThatThrownBy(() -> service.parseToken(hs384Token()))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).getErrorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThatThrownBy(() -> service.parseToken(hs512Token()))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).getErrorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThatThrownBy(() -> service.parseToken(unsignedToken()))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).getErrorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThatThrownBy(() -> service.parseToken(missingSubjectToken()))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).getErrorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThatThrownBy(() -> service.parseToken(service.issueToken(actor, Duration.ofSeconds(-10))))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).getErrorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);

        String token = service.issueToken(actor, Duration.ofMinutes(5));
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("aa") ? "bb" : "aa");
        assertThatThrownBy(() -> service.parseToken(tampered))
                .isInstanceOf(InpatientException.class)
                .extracting(ex -> ((InpatientException) ex).getErrorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
    }

    private static JwtTokenService service(String secret) {
        SecurityProperties properties = new SecurityProperties();
        properties.setJwtSecret(secret);
        return new JwtTokenService(Clock.fixed(NOW, ZoneOffset.UTC), properties);
    }

    private static AuthenticatedActor actor() {
        return new AuthenticatedActor("10001", "attending_zhang", Set.of(RoleCode.ATTENDING), Set.of("W01"), "D01", "JWT");
    }

    private static String headerJson(String token) {
        String segment = token.substring(0, token.indexOf('.'));
        int pad = (4 - segment.length() % 4) % 4;
        byte[] json = Base64.getUrlDecoder().decode(segment + "=".repeat(pad));
        return new String(json, StandardCharsets.UTF_8);
    }

    private static String hs384Token() {
        return Jwts.builder()
                .subject("10001")
                .claim("roles", List.of("ATTENDING"))
                .expiration(Date.from(NOW.plusSeconds(600)))
                .signWith(new SecretKeySpec(SECRET_64.getBytes(StandardCharsets.UTF_8), "HmacSHA384"), Jwts.SIG.HS384)
                .compact();
    }

    private static String hs512Token() {
        return Jwts.builder()
                .subject("10001")
                .claim("roles", List.of("ATTENDING"))
                .expiration(Date.from(NOW.plusSeconds(600)))
                .signWith(new SecretKeySpec(SECRET_64.getBytes(StandardCharsets.UTF_8), "HmacSHA512"), Jwts.SIG.HS512)
                .compact();
    }

    private static String unsignedToken() {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"10001\",\"roles\":[\"ATTENDING\"]}".getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".";
    }

    private static String missingSubjectToken() {
        return Jwts.builder()
                .claim("username", "attending_zhang")
                .claim("roles", List.of("ATTENDING"))
                .issuedAt(Date.from(NOW))
                .expiration(Date.from(NOW.plusSeconds(600)))
                .signWith(new SecretKeySpec(SECRET_32.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), Jwts.SIG.HS256)
                .compact();
    }
}
