package com.carelink.inpatient.infrastructure.integration.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 跨组写接口的 Idempotency-Key。调用方显式传入时只校验长度；
 * 兼容入口按业务键确定性派生，超长时用 SHA-256 十六进制摘要，不用随机数换键。
 */
public final class IdempotencyKeys {

    private IdempotencyKeys() {
    }

    public static void requireValid(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isEmpty() || idempotencyKey.length() > 64) {
            throw new DomainExceptions.ValidationException("Idempotency-Key 长度必须为 1～64");
        }
    }

    public static String fit(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new DomainExceptions.ValidationException("无法派生 Idempotency-Key");
        }
        if (raw.length() <= 64) {
            return raw;
        }
        return sha256Hex(raw);
    }

    private static String sha256Hex(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
