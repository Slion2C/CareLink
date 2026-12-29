package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.auth.AuthProxyService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.integration.joint.YuAuthFeignClient;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.carelink.inpatient.infrastructure.security.YuUserProfileResolver;
import com.carelink.inpatient.interfaces.rest.AuthController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 统一登录跳转接收：code 换码（余组内部接口未实现时容错）、fragment token
 * 桥接验签、target 白名单、岗位准入、code/token 二选一。
 */
class AuthCallbackControllerTest {

    private final YuAuthFeignClient yuAuth = mock(YuAuthFeignClient.class);
    private final CommonInternalFeignClient commonInternal = mock(CommonInternalFeignClient.class);
    private final YuUserProfileResolver resolver = mock(YuUserProfileResolver.class);

    private AuthController controller(String mode, boolean yuJwtEnabled, String unifiedLoginUrl) {
        SecurityProperties properties = new SecurityProperties();
        properties.setYuJwtEnabled(yuJwtEnabled);
        @SuppressWarnings("unchecked")
        ObjectProvider<YuUserProfileResolver> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resolver);
        return new AuthController(new AuthProxyService(
                yuAuth, commonInternal, provider, properties, mode, false, unifiedLoginUrl));
    }

    private AuthController joint() {
        return controller("joint", true, "http://yu.example/login");
    }

    private void stubActor(String token, String userId, Set<RoleCode> roles,
                           WorkstationMode workstation) {
        when(resolver.resolve(eq("Bearer " + token), eq(userId), isNull(), eq(workstation)))
                .thenReturn(new AuthenticatedActor(
                        userId, "林知夏", roles, Set.of("W01"), "1001",
                        YuUserProfileResolver.AUTH_SOURCE_YU_JWT, Set.of(), workstation));
    }

    private static String jwtWithSubject(String subject) {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".signature";
    }

    @Test
    void modeExposesConfiguredUnifiedLoginUrl() {
        assertThat(joint().mode().data().unifiedLoginUrl())
                .isEqualTo("http://yu.example/login");
        assertThat(controller("joint", true, "  ").mode().data().unifiedLoginUrl()).isNull();
    }

    @Test
    void codeExchangeSuccessBridgesActorAndReturnsLoginView() {
        when(commonInternal.exchangeAuthCode(any())).thenReturn(new RemoteEnvelope<>(200, "成功",
                new CommonInternalFeignClient.YuExchangeResult("yu-token",
                        new CommonInternalFeignClient.YuWorkspaceUser(
                                "42", "doctor01", "林知夏", List.of("DOCTOR"),
                                "outpatient", "2026-12-29T08:00:00Z", null)),
                "trace", "2026-12-28T00:00:00Z"));
        stubActor("yu-token", "42", Set.of(RoleCode.DOCTOR), WorkstationMode.OUTPATIENT);

        AuthController.LoginView view = joint()
                .callback(new AuthController.CallbackCommand("one-time-code", null, "outpatient"))
                .data();

        assertThat(view.token()).isEqualTo("yu-token");
        assertThat(view.username()).isEqualTo("林知夏");
        assertThat(view.workstation()).isEqualTo("OUTPATIENT");
        verify(commonInternal).exchangeAuthCode(
                new CommonInternalFeignClient.YuExchangeRequest("one-time-code"));
    }

    @Test
    void exchangeNotImplementedOrExpiredCodeYieldsUnifiedChineseMessage() {
        // 余组换码接口尚未实现（404 抛错）与 code 过期/重复使用（非 200）同等容错。
        org.mockito.Mockito.doThrow(new RuntimeException("404 Not Found"))
                .when(commonInternal).exchangeAuthCode(any());
        assertThatThrownBy(() -> joint()
                .callback(new AuthController.CallbackCommand("code", null, "inpatient")))
                .isInstanceOf(DomainExceptions.ServiceAuthException.class)
                .hasMessage("登录跳转已失效，请重新登录");

        org.mockito.Mockito.doReturn(new RemoteEnvelope<>(401, "余组原文", null, "t", "ts"))
                .when(commonInternal).exchangeAuthCode(any());
        assertThatThrownBy(() -> joint()
                .callback(new AuthController.CallbackCommand("code", null, "inpatient")))
                .hasMessage("登录跳转已失效，请重新登录");
        verifyNoInteractions(resolver);
    }

    @Test
    void fragmentTokenBridgesWithSubjectAsExpectedUser() {
        String token = jwtWithSubject("42");
        stubActor(token, "42", Set.of(RoleCode.DOCTOR, RoleCode.ATTENDING), WorkstationMode.INPATIENT);

        AuthController.LoginView view = joint()
                .callback(new AuthController.CallbackCommand(null, token, "inpatient"))
                .data();

        assertThat(view.userId()).isEqualTo("42");
        assertThat(view.workstation()).isEqualTo("INPATIENT");
        verifyNoInteractions(commonInternal);
    }

    @Test
    void forgedTokenRejectedByBridgeYieldsUnifiedMessage() {
        String token = jwtWithSubject("42");
        when(resolver.resolve(any(), any(), isNull(), any()))
                .thenThrow(new RuntimeException("验签失败原文"));

        assertThatThrownBy(() -> joint()
                .callback(new AuthController.CallbackCommand(null, token, "outpatient")))
                .isInstanceOf(DomainExceptions.ServiceAuthException.class)
                .hasMessage("登录跳转已失效，请重新登录");
    }

    @Test
    void targetWhitelistAndCredentialExclusivityEnforced() {
        AuthController controller = joint();
        assertThatThrownBy(() -> controller
                .callback(new AuthController.CallbackCommand("code", null, "https://evil.example")))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessage("登录跳转目标不在允许范围内");
        assertThatThrownBy(() -> controller
                .callback(new AuthController.CallbackCommand("code", "token", "inpatient")))
                .hasMessage("登录跳转凭证无效，请重新登录");
        assertThatThrownBy(() -> controller
                .callback(new AuthController.CallbackCommand(null, null, "inpatient")))
                .hasMessage("登录跳转凭证无效，请重新登录");
        verifyNoInteractions(commonInternal, resolver);
    }

    @Test
    void workstationAdmissionAppliesToCallback() {
        String token = jwtWithSubject("7");
        stubActor(token, "7", Set.of(RoleCode.PATIENT), WorkstationMode.INPATIENT);

        assertThatThrownBy(() -> joint()
                .callback(new AuthController.CallbackCommand(null, token, "inpatient")))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("当前账号无权进入该工作台");
    }

    @Test
    void exchangeTargetMismatchWithUrlRejected() {
        when(commonInternal.exchangeAuthCode(any())).thenReturn(new RemoteEnvelope<>(200, "成功",
                new CommonInternalFeignClient.YuExchangeResult("yu-token",
                        new CommonInternalFeignClient.YuWorkspaceUser(
                                "42", "doctor01", "林知夏", List.of("DOCTOR"),
                                "inpatient", null, null)),
                "trace", "ts"));
        assertThatThrownBy(() -> joint()
                .callback(new AuthController.CallbackCommand("code", null, "outpatient")))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("当前账号无权进入该工作台");
        verifyNoInteractions(resolver);
    }

    @Test
    void logoutCallsYuInternalAndEvictsCache() {
        joint().logout("Bearer workspace-token");
        verify(commonInternal).logoutWorkspace("workspace-token");
        verify(resolver).evict("Bearer workspace-token");
    }

    @Test
    void nonJointOrBridgeDisabledRejectsCallbackBeforeExchange() {
        for (AuthController controller : List.of(
                controller("local-stub", true, ""),
                controller("joint", false, ""))) {
            assertThatThrownBy(() -> controller
                    .callback(new AuthController.CallbackCommand("code", null, "inpatient")))
                    .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                    .hasMessage("当前环境未开启统一登录跳转");
        }
        verifyNoInteractions(commonInternal, resolver);
    }
}
