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
}
