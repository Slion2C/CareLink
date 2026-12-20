package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.domain.exception.ErrorCode;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 余沈联合设计统一响应包装：code 为整数（成功 200，失败 50001~50012）。
 */
public record ApiResponse<T>(
        int code,
        String message,
        T data,
        String traceId,
        OffsetDateTime timestamp
) {
    public static final int SUCCESS_CODE = 200;

    public static <T> ApiResponse<T> ok(T data, String traceId) {
        return new ApiResponse<>(SUCCESS_CODE, "成功", data, traceId, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public static <T> ApiResponse<T> ok(T data, String message, String traceId) {
        return new ApiResponse<>(SUCCESS_CODE, message, data, traceId, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public static ApiResponse<Void> error(ErrorCode errorCode, String message, String traceId) {
        String safeMessage = (message == null || message.isBlank()) ? errorCode.getDefaultMessage() : message;
        return new ApiResponse<>(errorCode.getCode(), safeMessage, null, traceId, OffsetDateTime.now(ZoneOffset.UTC));
    }
}
