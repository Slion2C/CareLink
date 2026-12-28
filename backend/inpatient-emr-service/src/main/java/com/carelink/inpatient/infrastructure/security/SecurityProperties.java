package com.carelink.inpatient.infrastructure.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 认证配置只从环境变量或测试配置注入。application.yml 不写生产密钥。
 */
@ConfigurationProperties(prefix = "carelink.security")
public class SecurityProperties {

    private String jwtSecret = "";

    /**
     * 默认不信任浏览器可伪造的 X-User-* 头。只有显式打开且共享密钥匹配时才接受网关身份。
     */
    private boolean trustGatewayHeaders = false;

    private String gatewaySecret = "";

    /** 余组用户 JWT 兼容桥接开关：仅 joint 模式且显式开启时允许余组登录 JWT 访问沈组。 */
    private boolean yuJwtEnabled = false;

    /** 余组用户 JWT HS256 验签密钥（Base64，与余组 CARELINK_JWT_KEY 对齐），留空则不做本地验签。 */
    private String yuJwtKey = "";

    /** 余组实时账号资料（/api/v1/auth/me）内存短期缓存秒数。 */
    private long yuJwtCacheTtlSeconds = 30L;

    public String getJwtSecret() {
        return jwtSecret;
    }

    public void setJwtSecret(String jwtSecret) {
        this.jwtSecret = jwtSecret;
    }

    public boolean isTrustGatewayHeaders() {
        return trustGatewayHeaders;
    }

    public void setTrustGatewayHeaders(boolean trustGatewayHeaders) {
        this.trustGatewayHeaders = trustGatewayHeaders;
    }

    public String getGatewaySecret() {
        return gatewaySecret;
    }

    public void setGatewaySecret(String gatewaySecret) {
        this.gatewaySecret = gatewaySecret;
    }

    public boolean isYuJwtEnabled() {
        return yuJwtEnabled;
    }

    public void setYuJwtEnabled(boolean yuJwtEnabled) {
        this.yuJwtEnabled = yuJwtEnabled;
    }

    public String getYuJwtKey() {
        return yuJwtKey;
    }

    public void setYuJwtKey(String yuJwtKey) {
        this.yuJwtKey = yuJwtKey;
    }

    public long getYuJwtCacheTtlSeconds() {
        return yuJwtCacheTtlSeconds;
    }

    public void setYuJwtCacheTtlSeconds(long yuJwtCacheTtlSeconds) {
        this.yuJwtCacheTtlSeconds = yuJwtCacheTtlSeconds;
    }
}
