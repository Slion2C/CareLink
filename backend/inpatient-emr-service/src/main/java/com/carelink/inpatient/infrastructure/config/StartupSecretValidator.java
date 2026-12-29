package com.carelink.inpatient.infrastructure.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Base64;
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
 *    内部服务密钥必填且时间窗须为 1~3600 秒，否则拒绝启动（fail-closed）；
 *    HMAC（共享密钥签名）与服务令牌合成 actor（按调用方令牌区分身份）互斥，
 *    不得同时开启；余/李独立入站令牌、旧共用入站令牌与内部服务密钥的值
 *    不得重复（否则调用方身份不可区分），配置了独立入站令牌时入站接受
 *    X-Service-Token 开关不得关闭；
 * 6. joint 联调模式下五组 Base URL 必须显式配置为对方实际根地址，仍为
 *    host.docker.internal / localhost / 127.0.0.1 等本地默认址视为未配置；
 *    且服务令牌合成 actor 开关必须开启，或显式声明不用
 *    （CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED=true），
 *    二者皆未配置时 fail-closed 拒绝启动并点名。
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
            "carelink.integration.yu-service-token",
            "carelink.integration.li-service-token",
            "carelink.integration.li-exam-token",
            "carelink.integration.inbound-service-token",
            "carelink.integration.yu-inbound-token",
            "carelink.integration.li-inbound-token",
            "carelink.integration.shen-grant-key",
            "carelink.integration.li-grant-private-key",
            "carelink.security.yu-jwt-key",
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
        validateShenGrantKey(environment);
        // 李组 Grant 私钥配置非空时必须可解析为 >=2048 位 RSA 私钥（空=不签发降级）。
        com.carelink.inpatient.infrastructure.integration.joint.LiExamGrantSigner
                .validateConfigured(environment.getProperty(
                        "carelink.integration.li-grant-private-key"));
        validateYuJwtKey(environment);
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
        validateInboundCredentials(environment);
        if (!testProfile && MODE_JOINT.equals(mode)) {
            validateJointReadiness(environment);
        }
    }

    /**
     * 余组联调住院授权签名密钥护栏：配置非空时（无论 profile）必须为合法 Base64
     * 且解码长度至少 32 字节（HS256），否则拒绝启动；报错不回显密钥值。
     */
    private static void validateShenGrantKey(Environment environment) {
        String value = trimToEmpty(environment.getProperty("carelink.integration.shen-grant-key"));
        if (value.isEmpty()) {
            return;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "余组联调住院授权签名密钥 CARELINK_SHEN_GRANT_KEY 不是合法 Base64，拒绝启动", ex);
        }
        if (decoded.length < 32) {
            throw new IllegalStateException(
                    "余组联调住院授权签名密钥 CARELINK_SHEN_GRANT_KEY 解码长度不足 32 字节（当前 "
                            + decoded.length + " 字节），拒绝启动");
        }
    }

    /**
     * 余组用户 JWT 验签密钥护栏：配置非空时（无论 profile）必须为合法 Base64
     * 且解码长度至少 32 字节（HS256），否则拒绝启动；报错不回显密钥值。
     */
    private static void validateYuJwtKey(Environment environment) {
        String value = trimToEmpty(environment.getProperty("carelink.security.yu-jwt-key"));
        if (value.isEmpty()) {
            return;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "余组用户 JWT 验签密钥 CARELINK_YU_JWT_KEY 不是合法 Base64，拒绝启动", ex);
        }
        if (decoded.length < 32) {
            throw new IllegalStateException(
                    "余组用户 JWT 验签密钥 CARELINK_YU_JWT_KEY 解码长度不足 32 字节（当前 "
                            + decoded.length + " 字节），拒绝启动");
        }
    }

    /**
     * joint 联调就绪校验（第二阶段清单）：四个余组 Base URL 与李组 Base URL 必须显式
     * 配置为对方实际根地址（不含 /internal/v1、末尾无斜杠），仍为本地默认址
     * （host.docker.internal / localhost / 127.0.0.1 / ::1 / 0.0.0.0）或地址
     * 格式非法视为未配置；余组分配的 X-Service-Token 凭据必填。
     * 李组令牌未发时不阻断（出站仅内部密钥头兼容，待李组确认后补配）。
     * 服务令牌合成 actor 必须开启或显式声明不用，否则对方只带令牌调用
     * 沈组内部接口时会在下游鉴权处 401，属漏配，fail-closed 拒绝启动。
     */
    private static void validateJointReadiness(Environment environment) {
        List<String[]> baseUrls = List.of(
                new String[]{"carelink.common-base-url", "CARELINK_COMMON_BASE_URL"},
                new String[]{"carelink.registration-base-url", "CARELINK_REGISTRATION_BASE_URL"},
                new String[]{"carelink.pay-base-url", "CARELINK_PAY_BASE_URL"},
                new String[]{"carelink.ai-base-url", "CARELINK_AI_BASE_URL"},
                new String[]{"carelink.li-base-url", "CARELINK_LI_BASE_URL"});
        List<String> missing = new java.util.ArrayList<>();
        for (String[] item : baseUrls) {
            String value = environment.getProperty(item[0]);
            String url = value == null ? "" : value.trim();
            if (url.isEmpty() || isLocalDefaultOrInvalidHost(url)) {
                missing.add(item[1]);
            } else if (url.endsWith("/") || url.contains("/internal")) {
                throw new IllegalStateException(
                        "joint 联调 Base URL " + item[1] + " 须为对方服务根地址"
                                + "（不含 /internal/v1、末尾无斜杠），当前值：" + url + "，拒绝启动");
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "joint 联调模式必须显式配置各组 Base URL（当前未配置、仍为本地默认址"
                            + " host.docker.internal/localhost/127.0.0.1 或地址格式非法："
                            + String.join("、", missing)
                            + "），拒绝启动；请填对方私网/实际根地址");
        }
        // 余组认证入口（可选）：未单独配置时回落 common 地址不阻断；已配置则
        // 须为服务根地址（不含 /internal、/api/v1，末尾无斜杠），格式非法拒绝启动，
        // 避免登录/auth-me 静默打到错误路径只剩 401 难排查。
        String yuAuthUrl = environment.getProperty("carelink.yu-auth-base-url");
        String authUrl = yuAuthUrl == null ? "" : yuAuthUrl.trim();
        if (!authUrl.isEmpty()
                && (isLocalDefaultOrInvalidHost(authUrl) && !authUrl.equals(
                        trimToEmpty(environment.getProperty("carelink.common-base-url")))
                        || authUrl.endsWith("/") || authUrl.contains("/internal")
                        || authUrl.contains("/api/v1"))) {
            throw new IllegalStateException(
                    "余组认证入口 CARELINK_YU_AUTH_BASE_URL 须为余组服务根地址"
                            + "（不含 /internal、/api/v1、末尾无斜杠），当前值："
                            + authUrl + "，拒绝启动");
        }
        String yuToken = environment.getProperty("carelink.integration.yu-service-token");
        if (yuToken == null || yuToken.isBlank()) {
            throw new IllegalStateException(
                    "joint 联调模式必须配置余组分配的服务令牌（CARELINK_YU_SERVICE_TOKEN，"
                            + "X-Service-Token 原值），拒绝无凭据启动");
        }
        boolean actorEnabled = Boolean.parseBoolean(environment.getProperty(
                "carelink.integration.service-token-actor-enabled", "false").trim());
        boolean actorNotRequired = Boolean.parseBoolean(environment.getProperty(
                "carelink.integration.service-token-actor-not-required", "false").trim());
        if (!actorEnabled && !actorNotRequired) {
            throw new IllegalStateException(
                    "joint 联调模式必须开启服务令牌合成身份"
                            + "（CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED=true，"
                            + "并按调用方配置 CARELINK_YU_INBOUND_TOKEN /"
                            + " CARELINK_LI_INBOUND_TOKEN），或显式声明不用"
                            + "（CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_NOT_REQUIRED=true，"
                            + "对方调用沈组内部接口须另带用户 JWT），二者皆未配置拒绝启动");
        }
    }

    /** 本地默认/回环主机或无法解析出主机的地址：joint 下视为未配置。 */
    private static boolean isLocalDefaultOrInvalidHost(String url) {
        String host;
        try {
            host = java.net.URI.create(url).getHost();
        } catch (IllegalArgumentException ex) {
            return true;
        }
        if (host == null || host.isBlank()) {
            return true;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("localhost")
                || normalized.endsWith(".localhost")
                || normalized.equals("127.0.0.1")
                || normalized.equals("::1")
                || normalized.equals("0.0.0.0")
                || normalized.equals("host.docker.internal");
    }

    /**
     * 入站凭据分离校验：HMAC 共享密钥签名与按调用方令牌合成 actor 互斥；
     * 配置了余/李独立入站令牌时不得关闭接受 X-Service-Token；内部服务
     * 密钥、余/李独立入站令牌、旧共用入站令牌的值不得两两相同，
     * 否则凭据无法区分调用方身份（报错只点名配置项，不回显值）。
     */
    private static void validateInboundCredentials(Environment environment) {
        boolean hmacEnabled = Boolean.parseBoolean(environment.getProperty(
                "carelink.integration.internal-hmac-enabled", "false").trim());
        boolean actorEnabled = Boolean.parseBoolean(environment.getProperty(
                "carelink.integration.service-token-actor-enabled", "false").trim());
        if (hmacEnabled && actorEnabled) {
            throw new IllegalStateException(
                    "内部面 HMAC 验签（CARELINK_INTERNAL_HMAC_ENABLED=true）与服务令牌合成身份"
                            + "（CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED=true）互斥，拒绝启动："
                            + "HMAC 以三组共享内部密钥签名，只带本组入站令牌的调用方无从签名、"
                            + "身份亦无法按令牌区分；联调须二选一（HMAC 模式对方另带用户 JWT，"
                            + "或关闭 HMAC 按余/李独立入站令牌合成 actor）");
        }
        String yuInbound = trimToEmpty(environment.getProperty(
                "carelink.integration.yu-inbound-token"));
        String liInbound = trimToEmpty(environment.getProperty(
                "carelink.integration.li-inbound-token"));
        boolean acceptServiceToken = Boolean.parseBoolean(environment.getProperty(
                "carelink.integration.accept-service-token", "true").trim());
        if (!acceptServiceToken && (!yuInbound.isEmpty() || !liInbound.isEmpty())) {
            throw new IllegalStateException(
                    "已配置余/李独立入站令牌（CARELINK_YU_INBOUND_TOKEN /"
                            + " CARELINK_LI_INBOUND_TOKEN）但入站接受 X-Service-Token 已关闭"
                            + "（CARELINK_INTERNAL_ACCEPT_SERVICE_TOKEN=false），令牌将被忽略，"
                            + "拒绝启动；请改回 true 或清空独立入站令牌");
        }
        List<String[]> credentials = List.of(
                new String[]{"CARELINK_INTERNAL_SERVICE_SECRET",
                        trimToEmpty(environment.getProperty(
                                "carelink.integration.internal-service-secret"))},
                new String[]{"CARELINK_YU_INBOUND_TOKEN", yuInbound},
                new String[]{"CARELINK_LI_INBOUND_TOKEN", liInbound},
                new String[]{"CARELINK_INBOUND_SERVICE_TOKEN",
                        trimToEmpty(environment.getProperty(
                                "carelink.integration.inbound-service-token"))});
        for (int i = 0; i < credentials.size(); i++) {
            for (int j = i + 1; j < credentials.size(); j++) {
                String left = credentials.get(i)[1];
                String right = credentials.get(j)[1];
                if (!left.isEmpty() && left.equals(right)) {
                    throw new IllegalStateException(
                            "入站凭据 " + credentials.get(i)[0] + " 与 "
                                    + credentials.get(j)[0] + " 的值相同，无法区分调用方身份，"
                                    + "拒绝启动；请为各调用方分配互不相同的凭据");
                }
            }
        }
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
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
