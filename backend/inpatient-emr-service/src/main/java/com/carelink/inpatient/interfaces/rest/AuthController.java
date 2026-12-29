package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.YuAuthFeignClient;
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
import org.springframework.web.bind.annotation.RequestHeader;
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
 *
 * <p>POST /callback 为统一登录跳转接收（余组登录后跳沈组 /auth/callback）：
 * 一次性 code 经余组内部换码接口（私网 + 服务令牌）换 JWT，fragment token
 * 直接走桥接验签 + 实时角色复核；两者二选一，target 仅 outpatient/inpatient
 * 白名单，准入与返回同 /login。余组换码接口尚未实现时容错统一中文报错，
 * 不透传余组原文，code/token 不写日志。</p>
 */
@RestController
@RequestMapping("/api/inpatient/v1/auth")
public class AuthController {

    private final YuAuthFeignClient yuAuth;
    private final CommonInternalFeignClient commonInternal;
    private final ObjectProvider<YuUserProfileResolver> yuUserProfileResolverProvider;
    private final SecurityProperties securityProperties;
    private final String integrationMode;
    private final boolean demoAuthEnabled;
    private final String unifiedLoginUrl;

    public AuthController(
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

    @GetMapping("/mode")
    public ApiResponse<AuthModeView> mode() {
        return ApiResponse.ok(new AuthModeView(
                integrationMode,
                demoAuthEnabled,
                realLoginEnabled(),
                // 统一登录入口（余组登录页）配置化下发；未配置为 null，
                // 前端 joint 下回退账号密码表单，不写死余组地址。
                unifiedLoginUrl.isBlank() ? null : unifiedLoginUrl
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

        YuAuthFeignClient.YuLoginResult result = yuLogin(
                command.username().trim(), command.password());
        return ApiResponse.ok(buildLoginView(
                result.token().trim(), result.userId(),
                firstNonBlank(result.realName(), result.username()),
                workstation, AuthController::invalidCredentials),
                TraceContext.currentTraceId());
    }

    /**
     * 统一登录跳转接收：code（推荐，一次性）与 token（fragment 联调期）二选一。
     * target 白名单 outpatient/inpatient（大小写不敏感），缺省住院；
     * 岗位准入沿用 {@link #requireWorkstationAdmission}，返回同形 LoginView。
     */
    @PostMapping("/callback")
    public ApiResponse<LoginView> callback(@RequestBody(required = false) CallbackCommand command) {
        if (!realLoginEnabled()) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    "当前环境未开启统一登录跳转");
        }
        if (command == null) {
            throw new DomainExceptions.ValidationException("登录跳转参数不能为空");
        }
        WorkstationMode requested = parseTarget(command.target());
        boolean hasCode = command.code() != null && !command.code().isBlank();
        boolean hasToken = command.token() != null && !command.token().isBlank();
        if (hasCode == hasToken) {
            throw new DomainExceptions.ValidationException(
                    "登录跳转凭证无效，请重新登录");
        }
        if (hasCode) {
            CommonInternalFeignClient.YuExchangeResult exchanged =
                    exchangeCode(command.code().trim());
            CommonInternalFeignClient.YuWorkspaceUser user = exchanged.user();
            // 以换码返回的 user.target 为准，不采信地址栏 target；不一致拒绝。
            WorkstationMode workstation = parseTarget(user.target());
            if (workstation == null || (requested != null && requested != workstation)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前账号无权进入该工作台");
            }
            return ApiResponse.ok(buildLoginView(
                    exchanged.token().trim(), user.userId(),
                    firstNonBlank(user.realName(), user.username()),
                    workstation, AuthController::callbackInvalid, true),
                    TraceContext.currentTraceId());
        }
        WorkstationMode workstation = requested == null
                ? WorkstationMode.INPATIENT : requested;
        String token = command.token().trim();
        // 仅取未验签 subject 作为桥接期望账号，身份以桥接验签 + auth/me 实时复核为准，
        // 不信任前端传的角色/科室；subject 缺失时由桥接以 auth/me 结果为准。
        return ApiResponse.ok(buildLoginView(
                token, jwtSubject(token), null,
                workstation, AuthController::callbackInvalid, true),
                TraceContext.currentTraceId());
    }

    /** 桥接实时角色 + 工作站准入 + 同形会话视图，/login 与 /callback 共用。 */
    private LoginView buildLoginView(
            String token, String userId, String fallbackName,
            WorkstationMode workstation,
            java.util.function.Supplier<DomainExceptions.ServiceAuthException> failure) {
        return buildLoginView(token, userId, fallbackName, workstation, failure, false);
    }

    private LoginView buildLoginView(
            String token, String userId, String fallbackName,
            WorkstationMode workstation,
            java.util.function.Supplier<DomainExceptions.ServiceAuthException> failure,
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
        return new LoginView(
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

    /** target 白名单：outpatient/inpatient（兼容大写枚举名），其余拒绝，防开放重定向。 */
    private static WorkstationMode parseTarget(String target) {
        if (target == null || target.isBlank()) {
            return null;
        }
        return switch (target.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "outpatient" -> WorkstationMode.OUTPATIENT;
            case "inpatient" -> WorkstationMode.INPATIENT;
            default -> throw new DomainExceptions.ValidationException(
                    "登录跳转目标不在允许范围内");
        };
    }

    /**
     * 一次性 code 换 JWT：调余组内部 POST /internal/v1/auth/exchange
     * （私网 + 服务令牌，由 CommonInternalFeignClient 的 JointFeignConfig 注入）。
     * 余组尚未实现/ code 过期或已使用/网络失败一律容错为统一中文报错，
     * 不透传余组原文、不记录 code。
     */
    private CommonInternalFeignClient.YuExchangeResult exchangeCode(String code) {
        RemoteEnvelope<CommonInternalFeignClient.YuExchangeResult> envelope;
        try {
            envelope = commonInternal.exchangeAuthCode(
                    new CommonInternalFeignClient.YuExchangeRequest(code));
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

    /** 转发余组 AUTH-02；任何失败统一 401，不泄露余组原文、不记录密码/token。 */
    private YuAuthFeignClient.YuLoginResult yuLogin(String username, String password) {
        RemoteEnvelope<YuAuthFeignClient.YuLoginResult> envelope;
        try {
            envelope = yuAuth.login(
                    new YuAuthFeignClient.YuLoginRequest(username, password));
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

    /** 桥接实时角色/科室/病区；桥接失败（含账号停用）统一 401 文案（由调用方决定）。 */
    private AuthenticatedActor resolveActor(
            String token, String userId, WorkstationMode workstation,
            java.util.function.Supplier<DomainExceptions.ServiceAuthException> failure) {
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

    /** 15 号文档 target 准入：门诊须 DOCTOR；住院须 DOCTOR+职级、护士或质控。 */
    private static void requireTargetAdmission(
            AuthenticatedActor actor, WorkstationMode workstation) {
        java.util.Set<RoleCode> roles = actor.roles();
        boolean admitted = workstation == WorkstationMode.OUTPATIENT
                ? roles.contains(RoleCode.DOCTOR)
                : (roles.contains(RoleCode.DOCTOR) && (roles.contains(RoleCode.RESIDENT)
                        || roles.contains(RoleCode.ATTENDING) || roles.contains(RoleCode.CHIEF)))
                        || roles.contains(RoleCode.NURSE) || roles.contains(RoleCode.HEAD_NURSE)
                        || roles.contains(RoleCode.QC_OFFICER);
        if (!admitted) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    "当前账号无权进入该工作台");
        }
    }

    /** 退出：调余组内部 logout 注销会话并清本地缓存；远端失败仍清本地。 */
    @PostMapping("/logout")
    public ApiResponse<Object> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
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
        return ApiResponse.ok(null, TraceContext.currentTraceId());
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

    private static DomainExceptions.ServiceAuthException callbackInvalid() {
        return new DomainExceptions.ServiceAuthException(
                "登录跳转已失效，请重新登录");
    }

    /** 未验签读取 JWT subject（sub/userId）仅作桥接期望账号；解析失败返回 null。 */
    private static String jwtSubject(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                return null;
            }
            byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode claims = new ObjectMapper()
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
            boolean realLoginEnabled,
            String unifiedLoginUrl
    ) {
    }

    public record LoginCommand(String username, String password, String workstation) {
    }

    /** 统一登录跳转接收：code 与 token 二选一，target 仅 outpatient/inpatient。 */
    public record CallbackCommand(String code, String token, String target) {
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
