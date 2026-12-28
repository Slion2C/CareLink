package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 沈组向余组签发的短期住院授权令牌（X-CareLink-Grant），100% 兼容余组
 * {@code InpatientGrant.parse/allows}：HS256、iss=carelink-shen、aud=carelink-yu、
 * 60 秒有效，按用途限定 scope 与精确患者/就诊依据 items。未配置密钥或非住院用途不签发。
 * 本类不写任何日志，令牌与密钥均不出现在日志中。
 */
@Component
public class ShenInpatientGrantSigner {

    public static final String ISSUER = "carelink-shen";
    public static final String AUDIENCE = "carelink-yu";
    public static final String SCOPE_PATIENT_READ = "patient:read";
    public static final String SCOPE_ADMISSION_CREATE = "admission:create";

    private static final long TTL_SECONDS = 60;

    private final SecretKey key;
    private final Clock clock;

    @Autowired
    public ShenInpatientGrantSigner(@Value("${carelink.integration.shen-grant-key:}") String base64Key) {
        this(base64Key, Clock.systemUTC());
    }

    public ShenInpatientGrantSigner(String base64Key, Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        if (base64Key == null || base64Key.isBlank()) {
            this.key = null;
        } else {
            this.key = Keys.hmacShaKeyFor(Base64.getDecoder().decode(base64Key.trim()));
        }
    }

    public boolean isEnabled() {
        return key != null;
    }

    public String signSingle(String actorUserId, String patientId, String purpose,
                             String registrationId, String encounterId, String applicationId) {
        if (!eligible(actorUserId, purpose) || isBlank(patientId)) {
            return null;
        }
        Map<String, Object> item = itemMap(patientId, registrationId, encounterId, applicationId);
        boolean admissionCreate = PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION.equals(purpose)
                && isBlank(applicationId);
        return sign(actorUserId.trim(), purpose, List.of(item), admissionCreate);
    }

    public String signBatch(String actorUserId, String purpose, List<PatientPort.PatientBatchItem> items) {
        if (!eligible(actorUserId, purpose) || items == null || items.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> itemMaps = new ArrayList<>(items.size());
        for (PatientPort.PatientBatchItem item : items) {
            if (item == null || isBlank(item.patientId())) {
                return null;
            }
            itemMaps.add(itemMap(
                    item.patientId(), item.registrationId(), item.encounterId(), item.applicationId()));
        }
        PatientPort.PatientBatchItem first = items.get(0);
        boolean admissionCreate = PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION.equals(purpose)
                && itemMaps.size() == 1 && isBlank(first.applicationId());
        return sign(actorUserId.trim(), purpose, itemMaps, admissionCreate);
    }

    private boolean eligible(String actorUserId, String purpose) {
        return key != null
                && !isBlank(actorUserId)
                && purpose != null
                && purpose.startsWith("INPATIENT_");
    }

    private String sign(String actorUserId, String purpose,
                        List<Map<String, Object>> itemMaps, boolean admissionCreate) {
        Instant issuedAt = clock.instant();
        var builder = Jwts.builder()
                .issuer(ISSUER)
                .audience().add(AUDIENCE).and()
                .subject(actorUserId)
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(issuedAt.plusSeconds(TTL_SECONDS)))
                .claim("purpose", purpose)
                .claim("scope", admissionCreate ? SCOPE_ADMISSION_CREATE : SCOPE_PATIENT_READ)
                .claim("items", itemMaps);
        if (admissionCreate) {
            builder.claim("intakeRef", nonBlankTraceIdOrUuid());
        }
        return builder.signWith(key, Jwts.SIG.HS256).compact();
    }

    private static Map<String, Object> itemMap(String patientId, String registrationId,
                                               String encounterId, String applicationId) {
        Map<String, Object> item = new LinkedHashMap<>();
        putIfPresent(item, "patientId", patientId);
        putIfPresent(item, "registrationId", registrationId);
        putIfPresent(item, "encounterId", encounterId);
        putIfPresent(item, "applicationId", applicationId);
        return item;
    }

    private static void putIfPresent(Map<String, Object> item, String key, String value) {
        if (!isBlank(value)) {
            item.put(key, value.trim());
        }
    }

    private static String nonBlankTraceIdOrUuid() {
        String traceId = TraceContext.currentTraceId();
        return isBlank(traceId) ? UUID.randomUUID().toString() : traceId.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
