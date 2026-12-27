package com.carelink.inpatient.infrastructure.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 内部面（/internal/**）HMAC-SHA256 签名：共享密钥即内部服务密钥
 * （CARELINK_INTERNAL_SERVICE_SECRET），与既有密钥头同一密钥，不新增密钥分发。
 *
 * <p>请求头：
 * <ul>
 *   <li>{@code X-Internal-Service-Secret}：既有共享密钥头（不变，兼容联调）；</li>
 *   <li>{@code X-Internal-Service-Id}：既有服务标识头（不变）；</li>
 *   <li>{@code X-Internal-Timestamp}：Unix epoch 秒（十进制）；</li>
 *   <li>{@code X-Internal-Signature}：{@code sha256=<小写十六进制 HMAC>}。</li>
 * </ul>
 *
 * <p>规范串（UTF-8，行间 {@code \n}，无尾随换行）：
 * <pre>
 * METHOD（大写）
 * pathWithQuery（原始编码路径，如 /internal/shen/v1/patients/1/allergies?purpose=EXAM_DIAGNOSIS；无查询串则只有路径）
 * timestamp（与 X-Internal-Timestamp 头原文一致）
 * serviceId（X-Internal-Service-Id 头值，缺失为空行）
 * sha256Hex(body 原始字节；无 body 为空字节串的哈希）
 * </pre>
 *
 * <p>防重放：验签方校验时间戳与本机时钟差不超过时间窗
 * （carelink.integration.internal-hmac-window-seconds，默认 300 秒）。
 * 时间窗内同一签名仍可重放；如需更强保证，后续再叠加 nonce 存储。
 */
public final class InternalHmacSigner {

    public static final String HEADER_TIMESTAMP = "X-Internal-Timestamp";
    public static final String HEADER_SIGNATURE = "X-Internal-Signature";
    public static final String SIGNATURE_PREFIX = "sha256=";
    public static final long DEFAULT_WINDOW_SECONDS = 300L;

    private InternalHmacSigner() {
    }

    /** 生成签名头值（sha256=&lt;hex&gt;）。secret 为空时返回 null（调用方不发签名头）。 */
    public static String sign(
            String secret,
            String method,
            String pathWithQuery,
            long timestampSeconds,
            String serviceId,
            byte[] body
    ) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        String canonical = canonical(method, pathWithQuery, Long.toString(timestampSeconds), serviceId, body);
        return SIGNATURE_PREFIX + HexFormat.of().formatHex(hmac(secret.trim(), canonical));
    }

    /**
     * 验签：时间戳格式/时间窗/签名任一不合规返回 false（不抛错，调用方统一 401）。
     * 签名比较常量时间；接受带 sha256= 前缀与裸十六进制两种头值。
     */
    public static boolean verify(
            String secret,
            String method,
            String pathWithQuery,
            String timestampHeader,
            String serviceId,
            byte[] body,
            String signatureHeader,
            long nowSeconds,
            long windowSeconds
    ) {
        if (secret == null || secret.isBlank()
                || timestampHeader == null || timestampHeader.isBlank()
                || signatureHeader == null || signatureHeader.isBlank()) {
            return false;
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException ex) {
            return false;
        }
        long window = windowSeconds < 1 ? DEFAULT_WINDOW_SECONDS : Math.min(windowSeconds, 3600L);
        if (Math.abs(nowSeconds - timestamp) > window) {
            return false;
        }
        String provided = signatureHeader.trim();
        if (provided.regionMatches(true, 0, SIGNATURE_PREFIX, 0, SIGNATURE_PREFIX.length())) {
            provided = provided.substring(SIGNATURE_PREFIX.length()).trim();
        }
        String canonical = canonical(method, pathWithQuery, timestampHeader.trim(), serviceId, body);
        String expected = HexFormat.of().formatHex(hmac(secret.trim(), canonical));
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    static String canonical(
            String method, String pathWithQuery, String timestamp, String serviceId, byte[] body) {
        return (method == null ? "" : method.trim().toUpperCase(java.util.Locale.ROOT))
                + "\n" + (pathWithQuery == null ? "" : pathWithQuery)
                + "\n" + (timestamp == null ? "" : timestamp.trim())
                + "\n" + (serviceId == null ? "" : serviceId.trim())
                + "\n" + sha256Hex(body);
    }

    static String sha256Hex(byte[] body) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(body == null ? new byte[0] : body));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static byte[] hmac(String secret, String canonical) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 不可用", ex);
        }
    }
}
