package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * 安全过滤器/配置统一错误响应写出器：与 ApiResponse 保持字节级一致的错误信封。
 * timestamp 直接输出 ISO-8601 带偏移字符串，兼容未注册 JavaTimeModule 的 ObjectMapper。
 */
public final class SecurityErrorResponseWriter {

    private SecurityErrorResponseWriter() {
    }

    record ErrorEnvelope(int code, String message, Object data, String traceId, String timestamp) {
    }

    public static void write(
            HttpServletResponse resp,
            ObjectMapper objectMapper,
            ErrorCode errorCode,
            String message,
            String traceId
    ) throws IOException {
        String safeMessage = (message == null || message.isBlank())
                ? errorCode.getDefaultMessage()
                : message;
        resp.setStatus(errorCode.getHttpStatus().value());
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(
                resp.getWriter(),
                new ErrorEnvelope(
                        errorCode.getCode(),
                        safeMessage,
                        null,
                        traceId,
                        DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                                OffsetDateTime.now(ZoneOffset.UTC))
                )
        );
    }
}
