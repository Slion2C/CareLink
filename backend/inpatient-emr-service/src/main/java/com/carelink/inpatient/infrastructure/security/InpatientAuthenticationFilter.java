package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Bearer JWT 优先。令牌无效时立即 401，不降级到网关头。
 * 只有 trustGatewayHeaders 打开且共享密钥匹配时，才读取网关注入的身份头。
 */
public class InpatientAuthenticationFilter extends OncePerRequestFilter {

    public static final String HEADER_AUTHORIZATION = "Authorization";
    public static final String HEADER_GATEWAY_SECRET = "X-Gateway-Secret";
    public static final String HEADER_USER_ID = "X-User-Id";
    public static final String HEADER_USER_NAME = "X-User-Name";
    public static final String HEADER_USER_ROLES = "X-User-Roles";
    public static final String HEADER_USER_WARDS = "X-User-Wards";
    public static final String HEADER_USER_DEPARTMENT = "X-User-Department";
    public static final String HEADER_SERVICE_SCOPES = "X-Service-Scopes";
    public static final String HEADER_USER_WORKSTATION = "X-User-Workstation";
    public static final String AUTH_SOURCE_GATEWAY = "GATEWAY";

    private final JwtTokenService jwtTokenService;
    private final SecurityProperties properties;
    private final ObjectMapper objectMapper;
    private final String metricsToken;
    private final YuJwtVerifier yuJwtVerifier;
    private final YuUserProfileResolver yuUserProfileResolver;

    public InpatientAuthenticationFilter(
            JwtTokenService jwtTokenService,
            SecurityProperties properties,
            ObjectMapper objectMapper
    ) {
        this(jwtTokenService, properties, objectMapper, "", null, null);
    }

    public InpatientAuthenticationFilter(
            JwtTokenService jwtTokenService,
            SecurityProperties properties,
            ObjectMapper objectMapper,
            String metricsToken
    ) {
        this(jwtTokenService, properties, objectMapper, metricsToken, null, null);
    }

    public InpatientAuthenticationFilter(
            JwtTokenService jwtTokenService,
            SecurityProperties properties,
            ObjectMapper objectMapper,
            String metricsToken,
            YuJwtVerifier yuJwtVerifier,
            YuUserProfileResolver yuUserProfileResolver
    ) {
        this.jwtTokenService = jwtTokenService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.metricsToken = metricsToken == null ? "" : metricsToken.trim();
        this.yuJwtVerifier = yuJwtVerifier;
        this.yuUserProfileResolver = yuUserProfileResolver;
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        String authorization = request.getHeader(HEADER_AUTHORIZATION);
        if (hasBearer(authorization)) {
            String token = authorization.substring(authorization.indexOf(' ') + 1).trim();
            if (isMetricsScrape(request, token)) {
                // Prometheus 抓取令牌不是 JWT：仅 /actuator/** 且与配置令牌恒定时间相等时跳过 JWT 解析，
                // 是否放行由 SecurityConfig 的 actuator 鉴权规则复核同一令牌。
                filterChain.doFilter(request, response);
                return;
            }
            try {
                AuthenticatedActor actor = jwtTokenService.parseToken(token);
                SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
            } catch (InpatientException ex) {
                if (!properties.isYuJwtEnabled() || yuUserProfileResolver == null) {
                    writeUnauthorized(response);
                    return;
                }
                try {
                    if (!authenticateYuJwt(request, response, authorization, token)) {
                        return;
                    }
                } catch (RuntimeException bridgeEx) {
                    writeUnauthorized(response);
                    return;
                }
            }
            try {
                BearerTokenContext.set(authorization.trim());
                filterChain.doFilter(request, response);
            } finally {
                BearerTokenContext.clear();
            }
            return;
        }
        if (properties.isTrustGatewayHeaders() && hasGatewayHeaders(request)) {
            try {
                AuthenticatedActor actor = actorFromGateway(request);
                SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
            } catch (InpatientException ex) {
                writeUnauthorized(response);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private boolean authenticateYuJwt(HttpServletRequest request, HttpServletResponse response,
                                      String authorization, String token) throws IOException {
        String expectedUserId = null;
        Instant expiresAt = null;
        if (yuJwtVerifier != null && yuJwtVerifier.isLocalVerifyEnabled()) {
            YuJwtVerifier.VerifiedYuToken verified = yuJwtVerifier.verify(token);
            expectedUserId = verified.userId();
            expiresAt = verified.expiresAt();
        }
        WorkstationMode workstation;
        try {
            workstation = WorkstationMode.parseOptional(request.getHeader(HEADER_USER_WORKSTATION));
        } catch (IllegalArgumentException ex) {
            writeUnauthorized(response);
            return false;
        }
        AuthenticatedActor actor = yuUserProfileResolver.resolve(
                authorization.trim(), expectedUserId, expiresAt, workstation);
        if (actor == null) {
            writeUnauthorized(response);
            return false;
        }
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        return true;
    }

    private boolean isMetricsScrape(HttpServletRequest request, String token) {
        return !metricsToken.isEmpty()
                && request.getRequestURI().startsWith("/actuator/")
                && MessageDigest.isEqual(metricsToken.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8));
    }

    private AuthenticatedActor actorFromGateway(HttpServletRequest request) {
        if (!secretMatches(request.getHeader(HEADER_GATEWAY_SECRET))) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "网关签名无效");
        }
        String userId = trimToNull(request.getHeader(HEADER_USER_ID));
        String rolesHeader = request.getHeader(HEADER_USER_ROLES);
        if (userId == null || rolesHeader == null || rolesHeader.isBlank()) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "网关身份缺少用户或角色");
        }
        WorkstationMode workstation;
        try {
            workstation = WorkstationMode.parseOptional(request.getHeader(HEADER_USER_WORKSTATION));
        } catch (IllegalArgumentException ex) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "网关工作站类型无效", ex);
        }
        return new AuthenticatedActor(
                userId,
                trimToNull(request.getHeader(HEADER_USER_NAME)),
                parseRoles(rolesHeader),
                parseWards(request.getHeader(HEADER_USER_WARDS)),
                trimToNull(request.getHeader(HEADER_USER_DEPARTMENT)),
                AUTH_SOURCE_GATEWAY,
                parseScopes(request.getHeader(HEADER_SERVICE_SCOPES)),
                workstation
        );
    }

    private boolean secretMatches(String provided) {
        String expected = properties.getGatewaySecret();
        if (expected == null || expected.isBlank()) {
            return false;
        }
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = provided == null ? new byte[0] : provided.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, providedBytes);
    }

    private static boolean hasBearer(String authorization) {
        if (authorization == null) {
            return false;
        }
        return authorization.regionMatches(true, 0, "Bearer ", 0, 7);
    }

    private static boolean hasGatewayHeaders(HttpServletRequest request) {
        return request.getHeader(HEADER_GATEWAY_SECRET) != null
                || request.getHeader(HEADER_USER_ID) != null
                || request.getHeader(HEADER_USER_NAME) != null
                || request.getHeader(HEADER_USER_ROLES) != null
                || request.getHeader(HEADER_USER_WARDS) != null
                || request.getHeader(HEADER_USER_DEPARTMENT) != null
                || request.getHeader(HEADER_SERVICE_SCOPES) != null
                || request.getHeader(HEADER_USER_WORKSTATION) != null;
    }

    private static Set<RoleCode> parseRoles(String raw) {
        Set<RoleCode> roles = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String token = part.trim();
            if (token.isEmpty()) {
                continue;
            }
            try {
                roles.add(RoleCode.valueOf(token));
            } catch (IllegalArgumentException ex) {
                throw new InpatientException(ErrorCode.UNAUTHORIZED, "网关角色无效", ex);
            }
        }
        if (roles.isEmpty()) {
            throw new InpatientException(ErrorCode.UNAUTHORIZED, "网关身份缺少角色");
        }
        return Set.copyOf(roles);
    }

    private static Set<String> parseWards(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> wards = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String wardId = part.trim();
            if (!wardId.isEmpty()) {
                wards.add(wardId);
            }
        }
        return Set.copyOf(wards);
    }

    private static Set<String> parseScopes(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> scopes = new LinkedHashSet<>();
        for (String part : raw.split("[,\\s]+")) {
            String scope = part.trim();
            if (!scope.isEmpty()) {
                scopes.add(scope);
            }
        }
        return scopes.isEmpty() ? Set.of() : Set.copyOf(scopes);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        SecurityErrorResponseWriter.write(
                response, objectMapper, ErrorCode.UNAUTHORIZED, null, TraceContext.currentTraceId());
    }
}
