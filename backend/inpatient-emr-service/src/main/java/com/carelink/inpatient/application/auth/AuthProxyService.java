package com.carelink.inpatient.application.auth;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.integration.joint.YuAuthFeignClient;
import com.carelink.inpatient.infrastructure.json.SharedObjectMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.carelink.inpatient.infrastructure.security.YuUserProfileResolver;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 真实登录、统一跳转换码与注销代理应用服务（从 AuthController 抽离跨组集成依赖）。
 */
@Service
public class AuthProxyService {

    private final YuAuthFeignClient yuAuth;
    private final CommonInternalFeignClient commonInternal;
    private final ObjectProvider<YuUserProfileResolver> yuUserProfileResolverProvider;
    private final SecurityProperties securityProperties;
    private final String integrationMode;
    private final boolean demoAuthEnabled;
    private final String unifiedLoginUrl;

    public AuthProxyService(
            YuAuthFeignClient yuAuth,
            CommonInternalFeignClient commonInternal,
            ObjectProvider<YuUserProfileResolver> yuUserProfileResolverProvider,
            SecurityProperties securityProperties,
            @Value("${carelink.integration.mode:}") String integrationMode,
            @Value("${carelink.security.demo-auth-enabled:false}") boolean demoAuthEnabled,
            @Value("${carelink.unified-login-url:}") String unifiedLoginUrl
    ) {
        this.yuAuth = yuAuth;
        this.commonInternal = commonInternal;
        this.yuUserProfileResolverProvider = yuUserProfileResolverProvider;
        this.securityProperties = securityProperties;
        this.integrationMode = integrationMode == null ? "" : integrationMode.trim();
        this.demoAuthEnabled = demoAuthEnabled;
        this.unifiedLoginUrl = unifiedLoginUrl == null ? "" : unifiedLoginUrl.trim();
    }

    public AuthModeData mode() {
        return new AuthModeData(
                integrationMode,
                demoAuthEnabled,
                realLoginEnabled(),
                unifiedLoginUrl.isBlank() ? null : unifiedLoginUrl
        );
    }

    public LoginData login(String username, String password, String rawWorkstation) {
        if (!realLoginEnabled()) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前环境未开启真实登录");
        }
        if (username == null || username.isBlank()) {
            throw new DomainExceptions.ValidationException("账号不能为空");
        }
        if (password == null || password.isBlank()) {
            throw new DomainExceptions.ValidationException("密码不能为空");
        }
        WorkstationMode workstation;
        try {
            workstation = WorkstationMode.parseOptional(rawWorkstation);
        } catch (IllegalArgumentException ex) {
            throw new DomainExceptions.ValidationException("工作站类型不在允许范围内");
        }
        YuAuthFeignClient.YuLoginResult result = yuLogin(username.trim(), password);
        return buildLoginData(
                result.token().trim(), result.userId(),
                firstNonBlank(result.realName(), result.username()),
                workstation, AuthProxyService::invalidCredentials, false);
    }

    public LoginData callback(String code, String token, String target) {
        if (!realLoginEnabled()) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前环境未开启统一登录跳转");
        }
        WorkstationMode requested = parseTarget(target);
        boolean hasCode = code != null && !code.isBlank();
        boolean hasToken = token != null && !token.isBlank();
        if (hasCode == hasToken) {
            throw new DomainExceptions.ValidationException("登录跳转凭证无效，请重新登录");
        }
        if (hasCode) {
            CommonInternalFeignClient.YuExchangeResult exchanged = exchangeCode(code.trim());
            CommonInternalFeignClient.YuWorkspaceUser user = exchanged.user();
            WorkstationMode workstation = parseTarget(user.target());
            if (workstation == null || (requested != null && requested != workstation)) {
                throw new DomainExceptions.AccessDeniedForResourceException("当前账号无权进入该工作台");
            }
            return buildLoginData(
                    exchanged.token().trim(), user.userId(),
                    firstNonBlank(user.realName(), user.username()),
                    workstation, AuthProxyService::callbackInvalid, true);
        }
        WorkstationMode workstation = requested == null ? WorkstationMode.INPATIENT : requested;
        String cleanToken = token.trim();
        return buildLoginData(
                cleanToken, jwtSubject(cleanToken), null,
                workstation, AuthProxyService::callbackInvalid, true);
    }

    public void logout(String authorization) {
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authorization.substring(7).trim();
            if (!token.isBlank() && realLoginEnabled()) {
                try {
                    commonInternal.logoutWorkspace(token);
                } catch (RuntimeException ignored) {
                    // 远端已失效/不可达时仍允许本地退出。
                }
                YuUserProfileResolver resolver = yuUserProfileResolverProvider == null
                        ? null : yuUserProfileResolverProvider.getIfAvailable();
                if (resolver != null) {
                    resolver.evict(authorization.trim());
                }
            }
        }
    }

    private LoginData buildLoginData(
            String token, String userId, String fallbackName,
            WorkstationMode workstation,
            Supplier<DomainExceptions.ServiceAuthException> failure,
            boolean strictTargetAdmission) {
        AuthenticatedActor actor = resolveActor(token, userId, workstation, failure);
        if (strictTargetAdmission) {
            requireTargetAdmission(actor, workstation);
        } else {
            requireWorkstationAdmission(actor, workstation);
        }
        String displayName = actor.username();
        if (displayName == null || displayName.isBlank()) {
            displayName = fallbackName;
        }
        return new LoginData(
                token,
                actor.userId(),
                displayName,
                actor.roles().stream().map(RoleCode::name).sorted().toList(),
                actor.wardIds().stream().sorted().toList(),
                actor.departmentId(),
                expiresInSeconds(token),
                workstation == null ? null : workstation.name()
        );
    }

    private static WorkstationMode parseTarget(String target) {
        if (target == null || target.isBlank()) {
            return null;
        }
        return switch (target.trim().toLowerCase(Locale.ROOT)) {
            case "outpatient" -> WorkstationMode.OUTPATIENT;
            case "inpatient" -> WorkstationMode.INPATIENT;
            default -> throw new DomainExceptions.ValidationException("登录跳转目标不在允许范围内");
        };
    }

    private CommonInternalFeignClient.YuExchangeResult exchangeCode(String code) {
        RemoteEnvelope<CommonInternalFeignClient.YuExchangeResult> envelope;
        try {
            envelope = commonInternal.exchangeAuthCode(new CommonInternalFeignClient.YuExchangeRequest(code));
        } catch (RuntimeException ex) {
            throw callbackInvalid();
        }
        if (envelope == null || envelope.code() != 200 || envelope.data() == null
                || envelope.data().token() == null || envelope.data().token().isBlank()
                || envelope.data().user() == null
                || envelope.data().user().userId() == null
                || envelope.data().user().userId().isBlank()) {
            throw callbackInvalid();
        }
        return envelope.data();
    }

    private boolean realLoginEnabled() {
        return "joint".equalsIgnoreCase(integrationMode)
                && securityProperties != null
                && securityProperties.isYuJwtEnabled();
    }

    private YuAuthFeignClient.YuLoginResult yuLogin(String username, String password) {
        RemoteEnvelope<YuAuthFeignClient.YuLoginResult> envelope;
        try {
            envelope = yuAuth.login(new YuAuthFeignClient.YuLoginRequest(username, password));
        } catch (RuntimeException ex) {
            throw invalidCredentials();
        }
        if (envelope == null || envelope.code() != 200 || envelope.data() == null
                || envelope.data().token() == null || envelope.data().token().isBlank()
                || envelope.data().userId() == null || envelope.data().userId().isBlank()) {
            throw invalidCredentials();
        }
        return envelope.data();
    }

    private AuthenticatedActor resolveActor(
            String token, String userId, WorkstationMode workstation,
            Supplier<DomainExceptions.ServiceAuthException> failure) {
        YuUserProfileResolver resolver = yuUserProfileResolverProvider == null
                ? null : yuUserProfileResolverProvider.getIfAvailable();
        if (resolver == null) {
            throw failure.get();
        }
        AuthenticatedActor actor;
        try {
            actor = resolver.resolve("Bearer " + token,
                    userId == null ? null : userId.trim(), null, workstation);
        } catch (RuntimeException ex) {
            throw failure.get();
        }
        if (actor == null || actor.userId() == null || actor.userId().isBlank()
                || actor.roles().isEmpty()) {
            throw failure.get();
        }
        return actor;
    }

    private static void requireTargetAdmission(AuthenticatedActor actor, WorkstationMode workstation) {
        Set<RoleCode> roles = actor.roles();
        boolean admitted = workstation == WorkstationMode.OUTPATIENT
                ? roles.contains(RoleCode.DOCTOR)
                : (roles.contains(RoleCode.DOCTOR) && (roles.contains(RoleCode.RESIDENT)
                        || roles.contains(RoleCode.ATTENDING) || roles.contains(RoleCode.CHIEF)))
                        || roles.contains(RoleCode.NURSE) || roles.contains(RoleCode.HEAD_NURSE)
                        || roles.contains(RoleCode.QC_OFFICER);
        if (!admitted) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号无权进入该工作台");
        }
    }

    private static void requireWorkstationAdmission(AuthenticatedActor actor, WorkstationMode workstation) {
        if (workstation == WorkstationMode.OUTPATIENT
                && actor.roles().stream().noneMatch(RoleCode::isOutpatientClinicalRole)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅医生角色可登录门诊医生站");
        }
        if (workstation == WorkstationMode.INPATIENT
                && actor.roles().stream().noneMatch(RoleCode::isStaff)) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者角色不能登录住院工作站");
        }
    }

    private static DomainExceptions.ServiceAuthException invalidCredentials() {
        return new DomainExceptions.ServiceAuthException("账号或密码不正确");
    }

    private static DomainExceptions.ServiceAuthException callbackInvalid() {
        return new DomainExceptions.ServiceAuthException("登录跳转已失效，请重新登录");
    }

    private static String jwtSubject(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return null;
            }
            byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode claims = SharedObjectMapper.INSTANCE
                    .readTree(new String(payload, StandardCharsets.UTF_8));
            for (String field : List.of("sub", "userId")) {
                JsonNode value = claims.path(field);
                if (value.isTextual() && !value.asText().isBlank()) {
                    return value.asText().trim();
                }
                if (value.isNumber()) {
                    return value.asText();
                }
            }
            return null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null ? null : second.trim();
    }

    private static long expiresInSeconds(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return 0L;
            }
            byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode exp = SharedObjectMapper.INSTANCE
                    .readTree(new String(payload, StandardCharsets.UTF_8)).path("exp");
            if (!exp.isNumber()) {
                return 0L;
            }
            return Math.max(0L, exp.asLong() - Instant.now().getEpochSecond());
        } catch (Exception ex) {
            return 0L;
        }
    }

    public record AuthModeData(
            String integrationMode,
            boolean demoAuthEnabled,
            boolean realLoginEnabled,
            String unifiedLoginUrl
    ) {
    }

    public record LoginData(
            String token,
            String userId,
            String username,
            List<String> roles,
            List<String> wardIds,
            String departmentId,
            long expiresInSeconds,
            String workstation
    ) {
    }
}
