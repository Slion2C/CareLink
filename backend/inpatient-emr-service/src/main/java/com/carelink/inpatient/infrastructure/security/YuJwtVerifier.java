package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

/**
 * 余组用户 JWT（iss=carelink-yu，HS256，含 jti 与 exp）兼容本地验签器。
 * 未配置密钥时不做本地验签（由远端 /api/v1/auth/me 复核）；本类不输出任何令牌或密钥日志。
 */
public final class YuJwtVerifier {

    public static final String ISSUER = "carelink-yu";

    private final SecretKey key;
    private final Clock clock;

    public YuJwtVerifier(String base64Key, Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        if (base64Key == null || base64Key.isBlank()) {
            this.key = null;
        } else {
            this.key = Keys.hmacShaKeyFor(Base64.getDecoder().decode(base64Key.trim()));
        }
    }

    public boolean isLocalVerifyEnabled() {
        return key != null;
    }

    public VerifiedYuToken verify(String token) {
        if (key == null || token == null || token.isBlank()) {
            throw unauthorized();
        }
        try {
            Jws<Claims> jws = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(ISSUER)
                    .clock(() -> Date.from(clock.instant()))
                    .build()
                    .parseSignedClaims(token);
            Claims claims = jws.getPayload();
            if (!"HS256".equals(jws.getHeader().getAlgorithm())) {
                throw unauthorized();
            }
            String userId = claims.getSubject();
            String sessionId = claims.getId();
            Date expiration = claims.getExpiration();
            if (userId == null || userId.isBlank()
                    || sessionId == null || sessionId.isBlank()
                    || expiration == null) {
                throw unauthorized();
            }
            return new VerifiedYuToken(userId.trim(), sessionId.trim(), expiration.toInstant());
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw unauthorized();
        }
    }

    private static InpatientException unauthorized() {
        return new InpatientException(ErrorCode.UNAUTHORIZED, "未登录或 Token 过期");
    }

    public record VerifiedYuToken(String userId, String sessionId, Instant expiresAt) {
    }
}
