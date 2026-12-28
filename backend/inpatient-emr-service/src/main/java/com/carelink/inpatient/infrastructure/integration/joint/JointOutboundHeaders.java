package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.security.TraceContext;

/**
 * 出站公共头。X-Request-Id 始终透传当前追踪号。
 * 内部服务标识按项写入：未配置或空白的 id / secret 不发对应头；本类不写日志。
 * 短期住院授权令牌 X-CareLink-Grant 由 {@code ShenInpatientGrantSigner} 统一签发；
 * 用户登录 Bearer 令牌仅向余组 /api/v1/** 透传，绝不转发至 /internal/** 或李组。
 */
public final class JointOutboundHeaders {

    public static final String HEADER_SERVICE_ID = "X-Internal-Service-Id";
    public static final String HEADER_SERVICE_SECRET = "X-Internal-Service-Secret";
    public static final String HEADER_SERVICE_TOKEN = "X-Service-Token";
    public static final String HEADER_ACTOR_USER_ID = "X-Actor-User-Id";
    public static final String HEADER_CARELINK_GRANT = "X-CareLink-Grant";
    public static final String HEADER_AUTHORIZATION = "Authorization";

    private JointOutboundHeaders() {
    }

    public static void apply(HeaderSink sink, String serviceId, String serviceSecret) {
        apply(sink, serviceId, serviceSecret, TraceContext.currentTraceId());
    }

    public static void apply(HeaderSink sink, String serviceId, String serviceSecret, String traceId) {
        apply(sink, serviceId, serviceSecret, null, traceId);
    }

    /**
     * serviceToken 为目标组分配的 X-Service-Token 凭据（余组/李组各一份，调用方按目标组
     * 传入，禁止跨组转发）；内部服务 id/secret 头保留兼容既有联调。
     */
    public static void apply(HeaderSink sink, String serviceId, String serviceSecret,
                             String serviceToken, String traceId) {
        String requestId = traceId == null || traceId.isBlank() ? TraceContext.currentTraceId() : traceId;
        sink.set(TraceContext.HEADER_REQUEST_ID, requestId);
        if (present(serviceId)) {
            sink.set(HEADER_SERVICE_ID, serviceId);
        }
        if (present(serviceSecret)) {
            sink.set(HEADER_SERVICE_SECRET, serviceSecret);
        }
        if (present(serviceToken)) {
            sink.set(HEADER_SERVICE_TOKEN, serviceToken.trim());
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    @FunctionalInterface
    public interface HeaderSink {
        void set(String name, String value);
    }
}
