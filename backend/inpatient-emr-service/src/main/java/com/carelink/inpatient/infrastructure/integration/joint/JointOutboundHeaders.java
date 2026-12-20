package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.security.TraceContext;

/**
 * 出站公共头。X-Request-Id 始终透传当前追踪号。
 * 内部服务标识按项写入：未配置或空白的 id / secret 不发对应头；本类不写日志。
 * 联合设计里的短期受信患者上下文（操作人、用途、就诊依据）仍由网关统一签发，这里不拼装、不签名。
 */
public final class JointOutboundHeaders {

    public static final String HEADER_SERVICE_ID = "X-Internal-Service-Id";
    public static final String HEADER_SERVICE_SECRET = "X-Internal-Service-Secret";

    private JointOutboundHeaders() {
    }

    public static void apply(HeaderSink sink, String serviceId, String serviceSecret) {
        apply(sink, serviceId, serviceSecret, TraceContext.currentTraceId());
    }

    public static void apply(HeaderSink sink, String serviceId, String serviceSecret, String traceId) {
        String requestId = traceId == null || traceId.isBlank() ? TraceContext.currentTraceId() : traceId;
        sink.set(TraceContext.HEADER_REQUEST_ID, requestId);
        if (present(serviceId)) {
            sink.set(HEADER_SERVICE_ID, serviceId);
        }
        if (present(serviceSecret)) {
            sink.set(HEADER_SERVICE_SECRET, serviceSecret);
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
