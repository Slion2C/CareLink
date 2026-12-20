package com.carelink.inpatient.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 病历签名密钥只从环境变量注入。测试档不改 application-test.yml 时，由 JWT 密钥域分离派生。
 */
@ConfigurationProperties(prefix = "carelink.emr")
public class EmrProperties {

    private String signatureSecret = "";

    public String getSignatureSecret() {
        return signatureSecret;
    }

    public void setSignatureSecret(String signatureSecret) {
        this.signatureSecret = signatureSecret;
    }
}
