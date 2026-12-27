package com.carelink.inpatient.infrastructure.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 启动 fail-closed 校验：
 * 1. 已知占位密钥（示例文件中的 change-me / local-demo / placeholder 等）拒绝启动；
 * 2. 集成模式 carelink.integration.mode 必须显式配置为 local-stub 或 joint，
 *    漏配/非法值拒绝启动，不再静默回落到本地桩；
 * 3. joint 联调模式下内部服务密钥必填；
 * 4. 本地演示面（演示登录 demo-auth、演示种子 seed、Swagger/api-docs）仅允许
 *    「local/dev/test profile + local-stub」本地演示组合，与 joint 模式、非本地
 *    profile 或无 profile（默认/公网部署）组合一律拒绝启动，避免任意角色演示 JWT、
 *    演示数据写入或接口文档暴露被带进联调或对外环境；
 * 5. 内部面 HMAC 验签开启（carelink.integration.internal-hmac-enabled=true）时
 *    内部服务密钥必填且时间窗须为 1~3600 秒，否则拒绝启动（fail-closed）。
 * test profile 仅豁免占位密钥与 joint 密钥必填（测试专用密钥），不豁免模式与演示护栏。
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
            "spring.data.redis.password",
            "carelink.metrics-token");

    static final String MODE_LOCAL_STUB = "local-stub";
    static final String MODE_JOINT = "joint";
    private static final Set<String> LOCAL_PROFILES = Set.of("local", "dev", "test");

    private final Environment environment;

    public StartupSecretValidator(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        validate(environment);
    }

    static void validate(Environment environment) {
        boolean testProfile = Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> "test".equalsIgnoreCase(profile));
        if (!testProfile) {
            for (String property : SECRET_PROPERTIES) {
                String value = environment.getProperty(property);
                if (value != null && isPlaceholder(value)) {
                    throw new IllegalStateException(
                            "配置 " + property + " 仍为已知占位密钥，拒绝启动；请通过环境变量注入真实密钥");
                }
            }
        }
        String mode = requireValidMode(environment);
        if (!testProfile && MODE_JOINT.equals(mode)) {
            String secret = environment.getProperty("carelink.integration.internal-service-secret");
            if (secret == null || secret.isBlank()) {
                throw new IllegalStateException(
                        "joint 联调模式必须配置内部服务密钥（CARELINK_INTERNAL_SERVICE_SECRET），拒绝无密钥启动");
            }
        }
        validateLocalOnlyFeature(environment, mode,
                "carelink.security.demo-auth-enabled",
                "演示登录（CARELINK_DEMO_AUTH_ENABLED=true）");
        validateLocalOnlyFeature(environment, mode,
                "carelink.seed.enabled",
                "演示种子（CARELINK_SEED_ENABLED=true）");
        validateLocalOnlyFeature(environment, mode,
                "carelink.swagger.enabled",
                "Swagger/api-docs（CARELINK_SWAGGER_ENABLED=true）");
        validateInternalHmac(environment);
    }

    /** HMAC 验签开启但无共享密钥/时间窗非法时拒绝启动，不静默降级为仅密钥头。 */
    private static void validateInternalHmac(Environment environment) {
        boolean hmacEnabled = Boolean.parseBoolean(environment.getProperty(
                "carelink.integration.internal-hmac-enabled", "false").trim());
        if (!hmacEnabled) {
            return;
        }
        String secret = environment.getProperty("carelink.integration.internal-service-secret");
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "内部面 HMAC 验签已开启（CARELINK_INTERNAL_HMAC_ENABLED=true）但未配置内部服务密钥"
                            + "（CARELINK_INTERNAL_SERVICE_SECRET），拒绝启动");
        }
        String window = environment.getProperty(
                "carelink.integration.internal-hmac-window-seconds", "300").trim();
        long seconds;
        try {
            seconds = Long.parseLong(window);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException(
                    "内部面 HMAC 时间窗 CARELINK_INTERNAL_HMAC_WINDOW_SECONDS 必须为整数秒（当前值："
                            + window + "），拒绝启动");
        }
        if (seconds < 1 || seconds > 3600) {
            throw new IllegalStateException(
                    "内部面 HMAC 时间窗 CARELINK_INTERNAL_HMAC_WINDOW_SECONDS 须在 1~3600 秒内（当前值："
                            + seconds + "），拒绝启动");
        }
    }

    /** 模式漏配/非法值 fail-closed：不再静默按 local-stub 装配本地桩。 */
    static String requireValidMode(Environment environment) {
        String raw = environment.getProperty("carelink.integration.mode");
        String mode = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!MODE_LOCAL_STUB.equals(mode) && !MODE_JOINT.equals(mode)) {
            throw new IllegalStateException(
                    "集成模式 carelink.integration.mode 未配置或取值非法（当前值："
                            + (raw == null || raw.isBlank() ? "未配置" : raw.trim())
                            + "），拒绝启动；请显式配置 CARELINK_INTEGRATION_MODE=local-stub（本地演示）或 joint（跨组联调）");
        }
        return mode;
    }

    /** 本地演示面统一护栏：开启时必须 local-stub + 纯本地 profile（local/dev/test）。 */
    private static void validateLocalOnlyFeature(
            Environment environment, String mode, String property, String label) {
        boolean enabled = Boolean.parseBoolean(
                environment.getProperty(property, "false").trim());
        if (!enabled) {
            return;
        }
        if (!MODE_LOCAL_STUB.equals(mode)) {
            throw new IllegalStateException(
                    label + "禁止与 joint 联调模式组合，拒绝启动；"
                            + "联调/对外环境请关闭该开关，本地演示请改用 local-stub 模式");
        }
        String[] profiles = environment.getActiveProfiles();
        boolean hasLocalProfile = Arrays.stream(profiles)
                .anyMatch(profile -> LOCAL_PROFILES.contains(profile.trim().toLowerCase(Locale.ROOT)));
        boolean hasNonLocalProfile = Arrays.stream(profiles)
                .anyMatch(profile -> !LOCAL_PROFILES.contains(profile.trim().toLowerCase(Locale.ROOT)));
        if (!hasLocalProfile || hasNonLocalProfile) {
            throw new IllegalStateException(
                    label + "仅允许本地演示 profile（local/dev）下开启，"
                            + "当前 profile 为 " + (profiles.length == 0 ? "未配置（默认）" : String.join(",", profiles))
                            + "，拒绝启动；本地演示请加 --spring.profiles.active=local，对外/公网部署请关闭该开关");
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
