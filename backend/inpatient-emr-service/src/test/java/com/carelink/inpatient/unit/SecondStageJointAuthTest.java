package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.config.StartupSecretValidator;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutboundHeaders;
import com.carelink.inpatient.infrastructure.integration.joint.JointRequestInterceptor;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.RequestTemplate;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 第二阶段联调清单沈组侧：服务令牌分流、入站双接受、joint 就绪护栏（五址拒本地默认、actor 开关必查、HMAC 互斥、入站凭据分离）。 */
class SecondStageJointAuthTest {

    @Test
    void outboundInterceptorSendsOnlyTargetGroupToken() {
        RequestTemplate yu = new RequestTemplate().method("GET")
                .uri("/internal/v1/departments/201");
        new JointRequestInterceptor("shen", "secret", "yu-token").apply(yu);
        assertThat(yu.headers().get(JointOutboundHeaders.HEADER_SERVICE_TOKEN))
                .containsExactly("yu-token");
        assertThat(yu.headers().get(JointOutboundHeaders.HEADER_SERVICE_SECRET))
                .containsExactly("secret");

        RequestTemplate li = new RequestTemplate().method("GET")
                .uri("/internal/li/v1/drugs/search");
        new JointRequestInterceptor("shen", "secret", "li-token").apply(li);
        assertThat(li.headers().get(JointOutboundHeaders.HEADER_SERVICE_TOKEN))
                .containsExactly("li-token");
    }

    @Test
    void inboundAcceptsServiceTokenOrSecretAndSwitchDisablesToken() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        InternalServiceGuardFilter guard = new InternalServiceGuardFilter(
                "secret", false, false, true, "inbound-token",
                false, 300, java.time.Clock.systemUTC(), mapper);
        assertThat(runGuard(guard, "X-Service-Token", "inbound-token")).isTrue();
        assertThat(runGuard(guard, "X-Service-Token", "secret")).isTrue();
        assertThat(runGuard(guard, "X-Internal-Service-Secret", "secret")).isTrue();
        assertThat(runGuard(guard, "X-Service-Token", "wrong")).isFalse();

        InternalServiceGuardFilter strict = new InternalServiceGuardFilter(
                "secret", false, false, false, "inbound-token",
                false, 300, java.time.Clock.systemUTC(), mapper);
        assertThat(runGuard(strict, "X-Service-Token", "inbound-token")).isFalse();
        assertThat(runGuard(strict, "X-Internal-Service-Secret", "secret")).isTrue();

        // 按调用方拆分的余/李独立入站令牌均可通过守卫，错值拒绝
        InternalServiceGuardFilter split = new InternalServiceGuardFilter(
                "secret", false, false, true, "inbound-token",
                "yu-inbound-token", "li-inbound-token",
                true, false, 300, java.time.Clock.systemUTC(), mapper);
        assertThat(runGuard(split, "X-Service-Token", "yu-inbound-token")).isTrue();
        assertThat(runGuard(split, "X-Service-Token", "li-inbound-token")).isTrue();
        assertThat(runGuard(split, "X-Service-Token", "yu-service-token")).isFalse();
    }

    private boolean runGuard(InternalServiceGuardFilter guard, String header, String value)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/shen/v1/allergy");
        request.addHeader(header, value);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> chained.set(true);
        guard.doFilter(request, response, chain);
        return chained.get();
    }

    @Test
    void jointStartupRequiresBaseUrlsAndYuToken() {
        MockEnvironment missing = new MockEnvironment()
                .withProperty("carelink.integration.mode", "joint")
                .withProperty("carelink.integration.internal-service-secret", "s3cret-value")
                .withProperty("carelink.common-base-url", "http://localhost:8081");
        assertThatThrownBy(() -> new StartupSecretValidator(missing).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_COMMON_BASE_URL");

        new StartupSecretValidator(jointReady()
                .withProperty("carelink.integration.service-token-actor-enabled", "true"))
                .afterPropertiesSet();
    }

    /** joint 就绪基线：密钥、余组令牌、五址实际地址齐备（actor 开关另行设置）。 */
    private MockEnvironment jointReady() {
        return new MockEnvironment()
                .withProperty("carelink.integration.mode", "joint")
                .withProperty("carelink.integration.internal-service-secret", "s3cret-value")
                .withProperty("carelink.integration.yu-service-token", "yu-token-value")
                .withProperty("carelink.common-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.registration-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.pay-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.ai-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.li-base-url", "http://100.64.0.3:8083");
    }

    @Test
    void jointRejectsLocalDefaultBaseUrlsForAllFiveAddresses() {
        String[][] addresses = {
                {"carelink.common-base-url", "CARELINK_COMMON_BASE_URL"},
                {"carelink.registration-base-url", "CARELINK_REGISTRATION_BASE_URL"},
                {"carelink.pay-base-url", "CARELINK_PAY_BASE_URL"},
                {"carelink.ai-base-url", "CARELINK_AI_BASE_URL"},
                {"carelink.li-base-url", "CARELINK_LI_BASE_URL"}};
        for (String[] address : addresses) {
            for (String localDefault : java.util.List.of(
                    "http://host.docker.internal:8081",
                    "http://localhost:8081",
                    "http://127.0.0.1:8081")) {
                MockEnvironment env = jointReady()
                        .withProperty("carelink.integration.service-token-actor-enabled", "true")
                        .withProperty(address[0], localDefault);
                assertThatThrownBy(() -> new StartupSecretValidator(env).afterPropertiesSet())
                        .as("%s=%s", address[1], localDefault)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(address[1])
                        .hasMessageContaining("host.docker.internal");
            }
        }
    }

    @Test
    void jointRequiresActorSwitchOrExplicitOptOut() {
        // 二者皆未配置：fail-closed 并点名两个开关
        assertThatThrownBy(() -> new StartupSecretValidator(jointReady()).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED")
                .hasMessageContaining("CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED")
                .hasMessageContaining("CARELINK_YU_INBOUND_TOKEN")
                .hasMessageContaining("CARELINK_LI_INBOUND_TOKEN");
        // 显式声明不用：可用（对方另带用户 JWT）
        new StartupSecretValidator(jointReady()
                .withProperty("carelink.integration.service-token-actor-not-required", "true"))
                .afterPropertiesSet();
        // 开启合成身份：可用
        new StartupSecretValidator(jointReady()
                .withProperty("carelink.integration.service-token-actor-enabled", "true")
                .withProperty("carelink.integration.yu-inbound-token", "yu-inbound-value")
                .withProperty("carelink.integration.li-inbound-token", "li-inbound-value"))
                .afterPropertiesSet();
    }

    @Test
    void hmacAndServiceTokenActorAreMutuallyExclusive() {
        MockEnvironment both = new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.integration.internal-service-secret", "s3cret-value")
                .withProperty("carelink.integration.internal-hmac-enabled", "true")
                .withProperty("carelink.integration.service-token-actor-enabled", "true");
        assertThatThrownBy(() -> new StartupSecretValidator(both).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("互斥")
                .hasMessageContaining("CARELINK_INTERNAL_HMAC_ENABLED")
                .hasMessageContaining("CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED");
    }

    @Test
    void inboundCredentialsMustBeDistinctAndAccepted() {
        // 余/李入站令牌同值：身份不可区分，拒绝并点名（不回显值）
        MockEnvironment duplicate = new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.integration.internal-service-secret", "s3cret-value")
                .withProperty("carelink.integration.yu-inbound-token", "same-value")
                .withProperty("carelink.integration.li-inbound-token", "same-value");
        assertThatThrownBy(() -> new StartupSecretValidator(duplicate).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_YU_INBOUND_TOKEN")
                .hasMessageContaining("CARELINK_LI_INBOUND_TOKEN")
                .hasMessageNotContaining("same-value");
        // 入站令牌等于内部密钥：同样拒绝
        MockEnvironment equalsSecret = new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.integration.internal-service-secret", "s3cret-value")
                .withProperty("carelink.integration.li-inbound-token", "s3cret-value");
        assertThatThrownBy(() -> new StartupSecretValidator(equalsSecret).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_LI_INBOUND_TOKEN");
        // 配置独立入站令牌却关闭接受 X-Service-Token：令牌被忽略，拒绝
        MockEnvironment notAccepted = new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.integration.internal-service-secret", "s3cret-value")
                .withProperty("carelink.integration.yu-inbound-token", "yu-inbound-value")
                .withProperty("carelink.integration.accept-service-token", "false");
        assertThatThrownBy(() -> new StartupSecretValidator(notAccepted).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CARELINK_INTERNAL_ACCEPT_SERVICE_TOKEN");
    }
}
