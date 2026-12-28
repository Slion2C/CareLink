package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * HS256 JWT。过期和签名失败都是 50002，不把令牌写进日志。
 */
@Service
public class JwtTokenService {

    public static final String AUTH_SOURCE_JWT = "JWT";

    private final Clock clock;
    private final SecretKey key;

    @Autowired
    public JwtTokenService(Clock clock, SecurityProperties properties) {
        this.clock = clock;
        String secret = properties.getJwtSecret() == null ? "" : properties.getJwtSecret();
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException("carelink.security.jwt-secret 至少需要 32 字节");
        }
        this.key = new SecretKeySpec(bytes, "HmacSHA256");
    }

    public JwtTokenService(SecurityProperties properties) {
        this(Clock.systemUTC(), properties);
    }

    /** 默认 8 小时有效期的签发便捷入口，语义与 issueToken 一致。 */
    public String createToken(AuthenticatedActor actor) {
        return issueToken(actor, Duration.ofHours(8));
    }

    public String issueToken(AuthenticatedActor actor, Duration ttl) {
        if (actor == null || actor.userId() == null || actor.userId().isBlank()) {
            throw new DomainExceptions.ValidationException("签发令牌缺少 userId");
        }
        if (ttl == null) {
            throw new DomainExceptions.ValidationException("签发令牌缺少有效期");
        }
        Instant now = clock.instant();
        var builder = Jwts.builder()
                .subject(actor.userId())
                .claim("username", actor.username())
                .claim("roles", actor.roles().stream().map(Enum::name).toList())
                .claim("wards", List.copyOf(actor.wardIds()))
                .claim("departmentId", actor.departmentId());
        if (!actor.scopes().isEmpty()) {
            builder.claim("scopes", List.copyOf(actor.scopes()));
        }
        if (actor.workstation() != null) {
            builder.claim("workstation", actor.workstation().name());
        }
        return builder
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    public AuthenticatedActor parseToken(String token) {
        if (token == null || token.isBlank()) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "未登录或 Token 过期");
        }
        try {
            Jws<Claims> jws = Jwts.parser()
                    .verifyWith(key)
                    .clock(() -> Date.from(clock.instant()))
                    .build()
                    .parseSignedClaims(token);
            if (!"HS256".equals(jws.getHeader().getAlgorithm())) {
                throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌算法无效");
            }
            Claims claims = jws.getPayload();
            if (claims.getSubject() == null || claims.getSubject().isBlank()) {
                throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌缺少用户");
            }
            return new AuthenticatedActor(
                    claims.getSubject(),
                    claims.get("username", String.class),
                    parseRoles(claims.get("roles")),
                    parseWards(claims.get("wards")),
                    claims.get("departmentId", String.class),
                    AUTH_SOURCE_JWT,
                    parseScopes(claims.get("scopes"), claims.get("scope")),
                    parseWorkstation(claims.get("workstation"))
            );
        } catch (InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "未登录或 Token 过期", ex);
        }
    }

    private static Set<RoleCode> parseRoles(Object raw) {
        if (!(raw instanceof Collection<?> values) || values.isEmpty()) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌缺少角色");
        }
        Set<RoleCode> roles = new LinkedHashSet<>();
        for (Object value : values) {
            if (value == null) {
                throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌角色无效");
            }
            try {
                roles.add(RoleCode.valueOf(value.toString()));
            } catch (IllegalArgumentException ex) {
                throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌角色无效", ex);
            }
        }
        return Set.copyOf(roles);
    }

    private static Set<String> parseWards(Object raw) {
        if (raw == null) {
            return Set.of();
        }
        if (!(raw instanceof Collection<?> values)) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌病区范围无效");
        }
        Set<String> wards = new LinkedHashSet<>();
        for (Object value : values) {
            if (value == null) {
                continue;
            }
            String wardId = value.toString().trim();
            if (!wardId.isEmpty()) {
                wards.add(wardId);
            }
        }
        return Set.copyOf(wards);
    }

    private static Set<String> parseScopes(Object scopesClaim, Object scopeClaim) {
        Set<String> scopes = new LinkedHashSet<>();
        collectScopes(scopes, scopesClaim);
        collectScopes(scopes, scopeClaim);
        return scopes.isEmpty() ? Set.of() : Set.copyOf(scopes);
    }

    private static WorkstationMode parseWorkstation(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String value)) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌工作站类型无效");
        }
        if (value.isBlank()) {
            return null;
        }
        try {
            return WorkstationMode.parseOptional(value);
        } catch (IllegalArgumentException ex) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌工作站类型无效", ex);
        }
    }

    private static void collectScopes(Set<String> target, Object raw) {
        if (raw == null) {
            return;
        }
        if (raw instanceof Collection<?> values) {
            for (Object value : values) {
                addScope(target, value == null ? null : value.toString());
            }
            return;
        }
        if (raw instanceof String text) {
            for (String part : text.trim().split("[\\s,]+")) {
                addScope(target, part);
            }
            return;
        }
        throw new InpatientException(ErrorCode.UNAUTHORIZED, "令牌 scope 无效");
    }

    private static void addScope(Set<String> target, String raw) {
        if (raw == null) {
            return;
        }
        String value = raw.trim();
        if (!value.isEmpty()) {
            target.add(value);
        }
    }
}
