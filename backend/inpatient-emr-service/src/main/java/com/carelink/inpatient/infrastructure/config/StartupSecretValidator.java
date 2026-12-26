package com.carelink.inpatient.infrastructure.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * 启动 fail-closed 校验：已知占位密钥（示例文件中的 change-me / local-demo /
 * placeholder 等）一律拒绝启动，避免把演示占位值带进对外环境；
 * joint 联调模式下内部服务密钥必填。test profile 豁免（测试专用密钥）。
 */
@Component
public class StartupSecretValidator implements InitializingBean {

    private static final List<String> PLACEHOLDER_MARKERS = List.of(
            "change-me", "changeme", "change_me", "local-demo", "placeholder",
            "please-change", "your-secret", "your_secret", "example-secret");

    private static final List<String> SECRET_PROPERTIES = List.of(
            "carelink.security.jwt-secret",
            "carelink.security.gateway-secret",
            "carelink.integration.internal-service-secret",
            "carelink.emr.signature-secret",
            "spring.datasource.password",
            "spring.data.redis.password");

    private final Environment environment;

    public StartupSecretValidator(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        validate(environment);
    }

    static void validate(Environment environment) {
        for (String profile : environment.getActiveProfiles()) {
            if ("test".equalsIgnoreCase(profile)) {
                return;
            }
        }
        for (String property : SECRET_PROPERTIES) {
            String value = environment.getProperty(property);
            if (value != null && isPlaceholder(value)) {
                throw new IllegalStateException(
                        "配置 " + property + " 仍为已知占位密钥，拒绝启动；请通过环境变量注入真实密钥");
            }
        }
        String mode = environment.getProperty("carelink.integration.mode", "local-stub");
        if ("joint".equalsIgnoreCase(mode.trim())) {
            String secret = environment.getProperty("carelink.integration.internal-service-secret");
            if (secret == null || secret.isBlank()) {
                throw new IllegalStateException(
                        "joint 联调模式必须配置内部服务密钥（CARELINK_INTERNAL_SERVICE_SECRET），拒绝无密钥启动");
            }
        }
    }

    static boolean isPlaceholder(String value) {
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (String marker : PLACEHOLDER_MARKERS) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        return false;
    }
}
