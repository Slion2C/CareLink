package com.carelink.inpatient.infrastructure.security;

import org.slf4j.MDC;

import java.util.UUID;

public final class TraceContext {

    public static final String HEADER_REQUEST_ID = "X-Request-Id";
    public static final String MDC_TRACE_ID = "traceId";

    private TraceContext() {
    }

    public static String currentTraceId() {
        String existing = MDC.get(MDC_TRACE_ID);
        if (existing != null && !existing.isBlank()) {
            return existing;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }
}
