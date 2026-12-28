package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.carelink.inpatient.infrastructure.security.YuUserProfileResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * 真实登录代理与登录模式探活。
 *
 * <p>GET /mode 供前端决定展示演示登录还是真实登录；POST /login 仅在 joint
 * 模式且余组 JWT 桥接开启（carelink.security.yu-jwt-enabled）时可用：转发
 * 余组 AUTH-02 换取余组 JWT，再经 {@link YuUserProfileResolver} 桥接实时
 * 角色/科室/病区并校验工作站准入，返回与演示登录同形的会话视图（token
 * 为余组 JWT，后续请求由余组 JWT 桥接鉴权）。密码与 token 不写日志，
 * 余组失败原文不透传，统一「账号或密码不正确」。</p>
 */
@RestController
@RequestMapping("/api/inpatient/v1/auth")
public class AuthController {

    private final CommonInternalFeignClient common;
    private final ObjectProvider<YuUserProfileResolver> yuUserProfileResolverProvider;
    private final SecurityProperties securityProperties;
    private final String integrationMode;
    private final boolean demoAuthEnabled;

    public AuthController(
            CommonInternalFeignClient common,
            ObjectProvider<YuUserProfileResolver> yuUserProfileResolverProvider,
            SecurityProperties securityProperties,
            @Value("${carelink.integration.mode:}") String integrationMode,
            @Value("${carelink.security.demo-auth-enabled:false}") boolean demoAuthEnabled
    ) {
        this.common = common;
        this.yuUserProfileResolverProvider = yuUserProfileResolverProvider;
        this.securityProperties = securityProperties;
        this.integrationMode = integrationMode == null ? "" : integrationMode.trim();
        this.demoAuthEnabled = demoAuthEnabled;
    }

    @GetMapping("/mode")
    public ApiResponse<AuthModeView> mode() {
        return ApiResponse.ok(new AuthModeView(
                integrationMode,
                demoAuthEnabled,
                realLoginEnabled()
        ), TraceContext.currentTraceId());
    }

    @PostMapping("/login")
    public ApiResponse<LoginView> login(@RequestBody(required = false) LoginCommand command) {
        if (!realLoginEnabled()) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    "当前环境未开启真实登录");
        }
        if (command == null || command.username() == null || command.username().isBlank()) {
            throw new DomainExceptions.ValidationException("账号不能为空");
        }
        if (command.password() == null || command.password().isBlank()) {
            throw new DomainExceptions.ValidationException("密码不能为空");
        }
        WorkstationMode workstation;
        try {
            workstation = WorkstationMode.parseOptional(command.workstation());
        } catch (IllegalArgumentException ex) {
            throw new DomainExceptions.ValidationException("工作站类型不在允许范围内");
        }

        CommonInternalFeignClient.YuLoginResult result = yuLogin(
                command.username().trim(), command.password());
        String token = result.token().trim();
        AuthenticatedActor actor = resolveActor(token, result.userId(), workstation);
        requireWorkstationAdmission(actor, workstation);

        String displayName = actor.username();
        if (displayName == null || displayName.isBlank()) {
            displayName = firstNonBlank(result.realName(), result.username());
        }
        return ApiResponse.ok(new LoginView(
                token,
                actor.userId(),
                displayName,
                actor.roles().stream().map(RoleCode::name).sorted().toList(),
                actor.wardIds().stream().sorted().toList(),
                actor.departmentId(),
                expiresInSeconds(token),
                workstation == null ? null : workstation.name()
        ), TraceContext.currentTraceId());
    }

    private boolean realLoginEnabled() {
        return "joint".equalsIgnoreCase(integrationMode)
                && securityProperties != null
                && securityProperties.isYuJwtEnabled();
    }

    /** 转发余组 AUTH-02；任何失败统一 401，不泄露余组原文、不记录密码/token。 */
    private CommonInternalFeignClient.YuLoginResult yuLogin(String username, String password) {
        RemoteEnvelope<CommonInternalFeignClient.YuLoginResult> envelope;
        try {
            envelope = common.login(
                    new CommonInternalFeignClient.YuLoginRequest(username, password));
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

    /** 桥接实时角色/科室/病区；桥接失败（含账号停用）同样统一 401 文案。 */
    private AuthenticatedActor resolveActor(
            String token, String userId, WorkstationMode workstation) {
        YuUserProfileResolver resolver = yuUserProfileResolverProvider == null
                ? null : yuUserProfileResolverProvider.getIfAvailable();
        if (resolver == null) {
            throw invalidCredentials();
        }
        AuthenticatedActor actor;
        try {
            actor = resolver.resolve("Bearer " + token, userId.trim(), null, workstation);
        } catch (RuntimeException ex) {
            throw invalidCredentials();
        }
        if (actor == null || actor.userId() == null || actor.userId().isBlank()
                || actor.roles().isEmpty()) {
            throw invalidCredentials();
        }
        return actor;
    }

    private static void requireWorkstationAdmission(
            AuthenticatedActor actor, WorkstationMode workstation) {
        if (workstation == WorkstationMode.OUTPATIENT
                && actor.roles().stream().noneMatch(RoleCode::isOutpatientClinicalRole)) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    "仅医生角色可登录门诊医生站");
        }
        if (workstation == WorkstationMode.INPATIENT
                && actor.roles().stream().noneMatch(RoleCode::isStaff)) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    "患者角色不能登录住院工作站");
        }
    }

    private static DomainExceptions.ServiceAuthException invalidCredentials() {
        return new DomainExceptions.ServiceAuthException("账号或密码不正确");
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null ? null : second.trim();
    }

    /** 从余组 JWT 的 exp 声明推导剩余秒数（仅展示用，验签在后续请求鉴权时进行）；解析失败为 0。 */
    private static long expiresInSeconds(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return 0L;
            }
            byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode exp = new ObjectMapper()
                    .readTree(new String(payload, StandardCharsets.UTF_8)).path("exp");
            if (!exp.isNumber()) {
                return 0L;
            }
            return Math.max(0L, exp.asLong() - Instant.now().getEpochSecond());
        } catch (Exception ex) {
            return 0L;
        }
    }

    public record AuthModeView(
            String integrationMode,
            boolean demoAuthEnabled,
            boolean realLoginEnabled
    ) {
    }

    public record LoginCommand(String username, String password, String workstation) {
    }

    /** 与 DemoAuthController.DemoTokenView 同形，前端可共用会话处理。 */
    public record LoginView(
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
