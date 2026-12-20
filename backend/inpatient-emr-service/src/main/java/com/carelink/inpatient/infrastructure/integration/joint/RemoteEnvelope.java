package com.carelink.inpatient.infrastructure.integration.joint;

/**
 * 余组统一响应。code 为整数，成功是 200。
 */
public record RemoteEnvelope<T>(
        int code,
        String message,
        T data,
        String traceId,
        String timestamp
) {
}
