package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;

/**
 * 跨组 HTTP / 业务码映射：403 与 50003 为越权，404 与 50004 为资源不存在，409 与 50008 为幂等冲突，其余失败视为外部依赖不可用。
 */
public final class JointErrorMapper {

    private JointErrorMapper() {
    }

    public static <T> T unwrap(int code, String message, T data) {
        if (code == 200) {
            if (data == null) {
                throw new DomainExceptions.ExternalServiceException(text(message, "外部服务返回空数据"));
            }
            return data;
        }
        throw fromBusinessCode(code, message);
    }

    public static RuntimeException fromHttpStatus(int status, String message) {
        if (status == 403) {
            return new DomainExceptions.AccessDeniedForResourceException(text(message, "外部服务拒绝访问"));
        }
        if (status == 404) {
            return new DomainExceptions.ResourceNotFoundException(text(message, "外部资源不存在"));
        }
        if (status == 409) {
            return new DomainExceptions.IdempotencyConflictException(text(message, "外部服务幂等冲突"));
        }
        return new DomainExceptions.ExternalServiceException(text(message, "外部服务调用失败 HTTP " + status));
    }

    public static RuntimeException fromBusinessCode(int code, String message) {
        if (code == 403 || code == 50003) {
            return new DomainExceptions.AccessDeniedForResourceException(text(message, "外部服务拒绝访问"));
        }
        if (code == 404 || code == 50004) {
            return new DomainExceptions.ResourceNotFoundException(text(message, "外部资源不存在"));
        }
        if (code == 409 || code == 50008) {
            return new DomainExceptions.IdempotencyConflictException(text(message, "外部服务幂等冲突"));
        }
        return new DomainExceptions.ExternalServiceException(text(message, "外部服务业务失败 code=" + code));
    }

    private static String text(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }
}
