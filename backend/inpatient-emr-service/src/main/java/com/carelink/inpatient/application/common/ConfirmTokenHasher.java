package com.carelink.inpatient.application.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 确认令牌哈希存库：库内只存 SHA-256 十六进制哈希（64 位），明文只回给签发方一次；
 * 校验时对入参令牌哈希后与库内值比对，库泄漏不能直接重放令牌。
 *
 * <p>存量明文过渡：校验双读（哈希优先、明文兜底），新签发只写哈希；
 * 助手令牌 10 分钟、归档令牌 5 分钟过期，部署后一个 TTL 内明文行自然失效，
 * 不做回填改写（避免迁移日志扩大泄漏面）。TTL 过后可删除双读兜底。</p>
 */
public final class ConfirmTokenHasher {

    private ConfirmTokenHasher() {
    }

    public static String hash(String token) {
        if (token == null) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.trim().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /** 库内值是否与入参令牌匹配：哈希比对优先，存量明文行兜底（过渡期）。 */
    public static boolean matches(String stored, String suppliedToken) {
        if (stored == null || suppliedToken == null || suppliedToken.isBlank()) {
            return false;
        }
        String supplied = suppliedToken.trim();
        return MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8),
                hash(supplied).getBytes(StandardCharsets.UTF_8))
                || MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }
}
