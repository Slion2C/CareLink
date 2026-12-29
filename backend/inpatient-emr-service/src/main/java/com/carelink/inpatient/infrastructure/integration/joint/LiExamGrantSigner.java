package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.LiExamPort;
import io.jsonwebtoken.Jwts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

/**
 * 沈组向李组签发的检查报告读取授权令牌（X-CareLink-Grant）：RS256 非对称签名，
 * 李组只持有沈组公钥验签，私钥不出沈组。iss=carelink-shen、aud=carelink-li、
 * scope=exam:read、sub=操作人，携带 patientId/registrationId 上下文，
 * 有效期 300 秒，kid 头标识密钥版本便于轮换。
 *
 * <p>私钥经环境变量 CARELINK_LI_GRANT_PRIVATE_KEY 注入，接受 PKCS#8 PEM
 * （含字面 \n 转义）或 Base64 编码的 PKCS#8 DER / PEM 全文。未配置时不签发
 * （降级：报告接口仅带李组检查 Bearer 凭据，由李组决定是否放行）；
 * 配置了但无法解析或密钥强度不足时构造即抛错，拒绝带病启动。
 * 本类不写日志，令牌与私钥均不出现在日志中。</p>
 */
@Component
public class LiExamGrantSigner {

    public static final String ISSUER = "carelink-shen";
    public static final String AUDIENCE = "carelink-li";
    public static final String SCOPE_EXAM_READ = "exam:read";
    public static final String DEFAULT_KID = "shen-li-report-v1";
    public static final long TTL_SECONDS = 300;

    private final RSAPrivateKey privateKey;
    private final String kid;
    private final Clock clock;

    @Autowired
    public LiExamGrantSigner(
            @Value("${carelink.integration.li-grant-private-key:}") String configuredKey,
            @Value("${carelink.integration.li-grant-kid:}") String configuredKid
    ) {
        this(configuredKey, configuredKid, Clock.systemUTC());
    }

    public LiExamGrantSigner(String configuredKey, String configuredKid, Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.kid = configuredKid == null || configuredKid.isBlank()
                ? DEFAULT_KID : configuredKid.trim();
        this.privateKey = parseConfiguredKey(configuredKey);
    }

    /** 未配置私钥的降级签发器（永不签发），供无 Grant 场景与旧构造兼容。 */
    public static LiExamGrantSigner disabled() {
        return new LiExamGrantSigner("", "", Clock.systemUTC());
    }

    public boolean isEnabled() {
        return privateKey != null;
    }

    public String kid() {
        return kid;
    }

    /**
     * 按已确认权限的读取上下文签发。未配置私钥、操作人为空、或患者/挂号
     * 上下文两者皆缺时返回 null（不签发，调用方降级为仅 Bearer）。
     * 权限确认本身由调用方（JointLiExamAdapter）完成，本方法不做鉴权。
     */
    public String sign(LiExamPort.ExamReadContext context) {
        if (privateKey == null || context == null
                || isBlank(context.actorUserId())
                || (isBlank(context.patientId()) && isBlank(context.registrationId()))) {
            return null;
        }
        Instant issuedAt = clock.instant();
        var builder = Jwts.builder()
                .header().keyId(kid).type("JWT").and()
                .issuer(ISSUER)
                .audience().add(AUDIENCE).and()
                .subject(context.actorUserId().trim())
                .id(UUID.randomUUID().toString())
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(issuedAt.plusSeconds(TTL_SECONDS)))
                .claim("scope", SCOPE_EXAM_READ);
        putIfPresent(builder, "patientId", context.patientId());
        putIfPresent(builder, "registrationId", context.registrationId());
        putIfPresent(builder, "examOrderId", context.examOrderId());
        putIfPresent(builder, "examRequestId", context.examRequestId());
        return builder.signWith(privateKey, Jwts.SIG.RS256).compact();
    }

    private static void putIfPresent(io.jsonwebtoken.JwtBuilder builder, String name, String value) {
        if (!isBlank(value)) {
            builder.claim(name, value.trim());
        }
    }

    /**
     * 启动护栏复用：配置非空时必须可解析为 >=2048 位 RSA 私钥，否则抛错
     * （不回显密钥值）。空配置合法（不签发降级）。
     */
    public static void validateConfigured(String configuredKey) {
        parseConfiguredKey(configuredKey);
    }

    private static RSAPrivateKey parseConfiguredKey(String configuredKey) {
        if (configuredKey == null || configuredKey.isBlank()) {
            return null;
        }
        try {
            byte[] der = decodeToDer(configuredKey.trim());
            RSAPrivateKey key = (RSAPrivateKey) KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(der));
            if (key.getModulus().bitLength() < 2048) {
                throw new IllegalStateException(
                        "李组 Grant 私钥 CARELINK_LI_GRANT_PRIVATE_KEY 强度不足 2048 位，拒绝启动");
            }
            return key;
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(
                    "李组 Grant 私钥 CARELINK_LI_GRANT_PRIVATE_KEY 无法解析"
                            + "（须为 PKCS#8 PEM 或其 Base64 编码），拒绝启动", ex);
        }
    }

    /** PEM（含 \n 转义）/ Base64 DER / Base64(PEM) 三种注入形态统一解到 DER。 */
    private static byte[] decodeToDer(String value) {
        String normalized = value.replace("\\n", "\n").trim();
        if (normalized.contains("BEGIN")) {
            return Base64.getMimeDecoder().decode(stripPemArmor(normalized));
        }
        byte[] decoded = Base64.getMimeDecoder().decode(normalized);
        String asText = new String(decoded, StandardCharsets.UTF_8);
        if (asText.contains("BEGIN")) {
            return Base64.getMimeDecoder().decode(stripPemArmor(asText));
        }
        return decoded;
    }

    private static String stripPemArmor(String pem) {
        return pem.replaceAll("-----BEGIN [^-]+-----", "")
                .replaceAll("-----END [^-]+-----", "")
                .replaceAll("\\s", "");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
