package com.carelink.inpatient.application.emr;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 签名密钥来自配置，或在未单独配置时从已校验的 JWT 密钥做域分离派生。
 */
final class EmrSignatureKeys {

    private static final String DOMAIN = "|emr-signature";
    private static final int MIN_BYTES = 32;

    private EmrSignatureKeys() {
    }

    static byte[] signingKey(String configuredSecret, String jwtSecret) {
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            byte[] raw = configuredSecret.getBytes(StandardCharsets.UTF_8);
            if (raw.length < MIN_BYTES) {
                throw new IllegalStateException("carelink.emr.signature-secret 至少需要 32 字节");
            }
            return raw;
        }
        byte[] jwtBytes = jwtSecret == null ? new byte[0] : jwtSecret.getBytes(StandardCharsets.UTF_8);
        if (jwtBytes.length < MIN_BYTES) {
            throw new IllegalStateException("缺少病历签名密钥，且 carelink.security.jwt-secret 不足 32 字节，无法派生");
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest((jwtSecret + DOMAIN).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
