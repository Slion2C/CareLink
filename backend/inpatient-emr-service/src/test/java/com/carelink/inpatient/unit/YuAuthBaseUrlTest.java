package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.YuAuthFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.YuAuthFeignConfig;
import feign.RequestTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 余组认证入口与业务入口分离：登录/auth-me 走独立 yu-auth 地址
 * （私网仅暴露 /internal 时填余组公网入口），业务仍走 common 私网；
 * 认证出站不携带服务令牌/内部密钥，避免内部凭据经公网外发。
 */
class YuAuthBaseUrlTest {

    @Test
    void authClientUsesIndependentBaseUrlAndCommonClientHasNoAuthMethods() throws Exception {
        FeignClient auth = YuAuthFeignClient.class.getAnnotation(FeignClient.class);
        assertThat(auth.url()).isEqualTo("${carelink.yu-auth-base-url}");
        assertThat(auth.configuration()).containsExactly(YuAuthFeignConfig.class);

        FeignClient common = CommonInternalFeignClient.class.getAnnotation(FeignClient.class);
        assertThat(common.url()).isEqualTo("${carelink.common-base-url}");
        assertThat(Arrays.stream(CommonInternalFeignClient.class.getDeclaredMethods())
                .map(m -> m.getName()))
                .doesNotContain("login", "getAuthMe");

        assertThat(YuAuthFeignClient.class.getMethod("login", YuAuthFeignClient.YuLoginRequest.class)
                .getAnnotation(PostMapping.class).value())
                .containsExactly("/api/v1/auth/login");
        assertThat(YuAuthFeignClient.class.getMethod("getAuthMe", String.class)
                .getAnnotation(GetMapping.class).value())
                .containsExactly("/api/v1/auth/me");
    }

    @Test
    void authOutboundHeadersCarryTraceIdOnlyNoInternalCredentials() {
        RequestTemplate template = new RequestTemplate();
        template.method("POST");
        template.uri("/api/v1/auth/login");

        new YuAuthFeignConfig().yuAuthRequestInterceptor().apply(template);

        assertThat(template.headers()).containsKey("X-Request-Id");
        assertThat(template.headers()).doesNotContainKeys(
                "X-Service-Token", "X-Internal-Service-Id",
                "X-Internal-Service-Secret", "X-Internal-Signature",
                "Authorization");
    }

    @Test
    void applicationYmlFallsBackToCommonBaseUrlWhenAuthUrlUnset() throws IOException {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.isRegularFile(dir.resolve(
                "backend/inpatient-emr-service/src/main/resources/application.yml"))) {
            dir = dir.getParent();
        }
        assertThat(dir).isNotNull();
        String yml = Files.readString(dir.resolve(
                "backend/inpatient-emr-service/src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
        assertThat(yml).contains(
                "yu-auth-base-url: ${CARELINK_YU_AUTH_BASE_URL:"
                        + "${CARELINK_COMMON_BASE_URL:http://localhost:8081}}");
    }
}
