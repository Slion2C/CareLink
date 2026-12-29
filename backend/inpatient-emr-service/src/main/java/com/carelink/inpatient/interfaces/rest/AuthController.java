package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.auth.AuthProxyService;
import com.carelink.inpatient.application.auth.AuthProxyService.AuthModeData;
import com.carelink.inpatient.application.auth.AuthProxyService.LoginData;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 真实登录代理、统一跳转回调与注销薄壳控制器（编排委托至 AuthProxyService）。
 */
@RestController
@RequestMapping("/api/inpatient/v1/auth")
public class AuthController {

    private final AuthProxyService authProxyService;

    public AuthController(AuthProxyService authProxyService) {
        this.authProxyService = authProxyService;
    }

    @GetMapping("/mode")
    public ApiResponse<AuthModeView> mode() {
        AuthModeData data = authProxyService.mode();
        return ApiResponse.ok(new AuthModeView(
                data.integrationMode(),
                data.demoAuthEnabled(),
                data.realLoginEnabled(),
                data.unifiedLoginUrl()
        ), TraceContext.currentTraceId());
    }

    @PostMapping("/login")
    public ApiResponse<LoginView> login(@RequestBody(required = false) LoginCommand command) {
        LoginData data = authProxyService.login(
                command == null ? null : command.username(),
                command == null ? null : command.password(),
                command == null ? null : command.workstation()
        );
        return ApiResponse.ok(toLoginView(data), TraceContext.currentTraceId());
    }

    @PostMapping("/callback")
    public ApiResponse<LoginView> callback(@RequestBody(required = false) CallbackCommand command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("登录跳转参数不能为空");
        }
        LoginData data = authProxyService.callback(command.code(), command.token(), command.target());
        return ApiResponse.ok(toLoginView(data), TraceContext.currentTraceId());
    }

    @PostMapping("/logout")
    public ApiResponse<Object> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        authProxyService.logout(authorization);
        return ApiResponse.ok(null, TraceContext.currentTraceId());
    }

    private static LoginView toLoginView(LoginData data) {
        return new LoginView(
                data.token(),
                data.userId(),
                data.username(),
                data.roles(),
                data.wardIds(),
                data.departmentId(),
                data.expiresInSeconds(),
                data.workstation()
        );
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

    public record CallbackCommand(String code, String token, String target) {
    }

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
