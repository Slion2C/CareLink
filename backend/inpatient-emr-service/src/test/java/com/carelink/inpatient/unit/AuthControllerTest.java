package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.auth.AuthProxyService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.YuAuthFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.carelink.inpatient.infrastructure.security.YuUserProfileResolver;
import com.carelink.inpatient.interfaces.rest.AuthController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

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
 * 真实登录代理：mode 探活、joint 登录成功桥接、密码错误统一文案、
 * 非 joint/未开桥接拒绝、门诊/住院工作站准入。
 */
class AuthControllerTest {

    private final YuAuthFeignClient common = mock(YuAuthFeignClient.class);
    private final YuUserProfileResolver resolver = mock(YuUserProfileResolver.class);

    private AuthController controller(String mode, boolean demoAuth, boolean yuJwtEnabled) {
        SecurityProperties properties = new SecurityProperties();
        properties.setYuJwtEnabled(yuJwtEnabled);
        @SuppressWarnings("unchecked")
        ObjectProvider<YuUserProfileResolver> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resolver);
        return new AuthController(new AuthProxyService(
                common, mock(CommonInternalFeignClient.class), provider, properties, mode, demoAuth, ""));
    }

    private void stubYuLoginSuccess() {
        when(common.login(any())).thenReturn(new RemoteEnvelope<>(200, "成功",
                new YuAuthFeignClient.YuLoginResult(
                        "yu-token", "42", "doctor01", "王医生", List.of("DOCTOR")),
                "trace", "2026-12-28T00:00:00Z"));
    }

    private void stubActor(Set<RoleCode> roles, WorkstationMode workstation) {
        when(resolver.resolve(eq("Bearer yu-token"), eq("42"), isNull(), eq(workstation)))
                .thenReturn(new AuthenticatedActor(
                        "42", "王医生", roles, Set.of("W01"), "1001",
                        YuUserProfileResolver.AUTH_SOURCE_YU_JWT, Set.of(), workstation));
    }

    @Test
    void modeReportsIntegrationDemoAndRealLoginFlags() {
        assertThat(controller("joint", false, true).mode().data())
                .isEqualTo(new AuthController.AuthModeView("joint", false, true, null));
        assertThat(controller("joint", true, false).mode().data())
                .isEqualTo(new AuthController.AuthModeView("joint", true, false, null));
        assertThat(controller("local-stub", true, true).mode().data())
                .isEqualTo(new AuthController.AuthModeView("local-stub", true, false, null));
    }

    @Test
    void jointLoginSuccessBridgesActorAndReturnsDemoShapedView() {
        stubYuLoginSuccess();
        stubActor(Set.of(RoleCode.DOCTOR, RoleCode.ATTENDING), WorkstationMode.INPATIENT);

        AuthController.LoginView view = controller("joint", false, true)
                .login(new AuthController.LoginCommand("doctor01", "secret", "INPATIENT"))
                .data();

        assertThat(view.token()).isEqualTo("yu-token");
        assertThat(view.userId()).isEqualTo("42");
        assertThat(view.username()).isEqualTo("王医生");
        assertThat(view.roles()).containsExactly("ATTENDING", "DOCTOR");
        assertThat(view.wardIds()).containsExactly("W01");
        assertThat(view.departmentId()).isEqualTo("1001");
        assertThat(view.workstation()).isEqualTo("INPATIENT");
        verify(common).login(new YuAuthFeignClient.YuLoginRequest("doctor01", "secret"));
    }

    @Test
    void wrongPasswordYieldsUnifiedMessageWithoutYuDetail() {
        when(common.login(any())).thenThrow(new RuntimeException("余组原文：密码错误次数过多"));

        assertThatThrownBy(() -> controller("joint", false, true)
                .login(new AuthController.LoginCommand("doctor01", "bad", "INPATIENT")))
                .isInstanceOf(DomainExceptions.ServiceAuthException.class)
                .hasMessage("账号或密码不正确")
                .satisfies(ex -> assertThat(((InpatientException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.UNAUTHORIZED));
        verifyNoInteractions(resolver);
    }

    @Test
    void non200OrMissingTokenYieldsUnifiedMessage() {
        when(common.login(any())).thenReturn(new RemoteEnvelope<>(401, "余组原文", null, "t", "ts"));
        assertThatThrownBy(() -> controller("joint", false, true)
                .login(new AuthController.LoginCommand("doctor01", "bad", null)))
                .hasMessage("账号或密码不正确");

        when(common.login(any())).thenReturn(new RemoteEnvelope<>(200, "成功",
                new YuAuthFeignClient.YuLoginResult(
                        " ", "42", "doctor01", null, List.of()), "t", "ts"));
        assertThatThrownBy(() -> controller("joint", false, true)
                .login(new AuthController.LoginCommand("doctor01", "bad", null)))
                .hasMessage("账号或密码不正确");
    }

    @Test
    void nonJointOrBridgeDisabledRejectsLoginBeforeCallingYu() {
        for (AuthController controller : List.of(
                controller("local-stub", true, true),
                controller("joint", false, false))) {
            assertThatThrownBy(() -> controller
                    .login(new AuthController.LoginCommand("doctor01", "secret", "INPATIENT")))
                    .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                    .hasMessage("当前环境未开启真实登录")
                    .satisfies(ex -> assertThat(((InpatientException) ex).getErrorCode())
                            .isEqualTo(ErrorCode.FORBIDDEN));
        }
        verifyNoInteractions(common, resolver);
    }

    @Test
    void blankCredentialsRejectedWithChineseValidation() {
        AuthController controller = controller("joint", false, true);
        assertThatThrownBy(() -> controller
                .login(new AuthController.LoginCommand(" ", "secret", null)))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessage("账号不能为空");
        assertThatThrownBy(() -> controller
                .login(new AuthController.LoginCommand("doctor01", "", null)))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessage("密码不能为空");
        verifyNoInteractions(common);
    }

    @Test
    void outpatientWorkstationRejectsNonClinicalDoctor() {
        stubYuLoginSuccess();
        stubActor(Set.of(RoleCode.NURSE), WorkstationMode.OUTPATIENT);

        assertThatThrownBy(() -> controller("joint", false, true)
                .login(new AuthController.LoginCommand("nurse01", "secret", "OUTPATIENT")))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("仅医生角色可登录门诊医生站");
    }

    @Test
    void inpatientWorkstationRejectsPurePatient() {
        stubYuLoginSuccess();
        stubActor(Set.of(RoleCode.PATIENT), WorkstationMode.INPATIENT);

        assertThatThrownBy(() -> controller("joint", false, true)
                .login(new AuthController.LoginCommand("patient01", "secret", "INPATIENT")))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("患者角色不能登录住院工作站");
    }
}
