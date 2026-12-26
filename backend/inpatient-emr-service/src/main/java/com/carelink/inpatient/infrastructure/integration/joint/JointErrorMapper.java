package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;

/**
 * 跨组 HTTP / 业务码映射。成功只认 body code==200（HTTP 201/202 且 body code 为 200 时同样成功）。
 * 业务码规则：403/404/409 本身，以及 42xxx（预约）/43xxx（缴费）/45xxx（公共）/50xxx（沈组）码段
 * 按尾号归类——尾号 003→403 权限不足、004→404 不存在、005/008/009→409 冲突（含幂等冲突，
 * 如 45003/45004/45005/42009/50008）；其余业务码一律 424 外部依赖不可用。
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
        if (status == 401) {
            return new DomainExceptions.ServiceAuthException(text(message, "内部服务鉴权失败，请检查服务密钥配置"));
        }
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
        int mapped = mappedStatus(code);
        if (mapped == 401) {
            return new DomainExceptions.ServiceAuthException(text(message, "内部服务鉴权失败，请检查服务密钥配置"));
        }
        if (mapped == 403) {
            return new DomainExceptions.AccessDeniedForResourceException(text(message, "外部服务拒绝访问"));
        }
        if (mapped == 404) {
            return new DomainExceptions.ResourceNotFoundException(text(message, "外部资源不存在"));
        }
        if (mapped == 409) {
            return new DomainExceptions.IdempotencyConflictException(text(message, "外部服务幂等冲突"));
        }
        return new DomainExceptions.ExternalServiceException(text(message, "外部服务业务失败 code=" + code));
    }

    /**
     * 业务码优先；业务码无法归类但 HTTP 状态已是 403/404/409 时回退 HTTP 状态，
     * 避免余组只给 HTTP 语义、body 用未知业务码时被误判为 424。
     */
    public static RuntimeException fromBusinessCodeOrHttp(int code, int httpStatus, String message) {
        if (mappedStatus(code) != 0) {
            return fromBusinessCode(code, message);
        }
        if (httpStatus == 401 || httpStatus == 403 || httpStatus == 404 || httpStatus == 409) {
            return fromHttpStatus(httpStatus, message);
        }
        return fromBusinessCode(code, message);
    }

    private static int mappedStatus(int code) {
        if (code == 401 || code == 403 || code == 404 || code == 409) {
            return code;
        }
        int prefix = code / 1000;
        if (prefix != 42 && prefix != 43 && prefix != 45 && prefix != 50) {
            return 0;
        }
        return switch (code % 1000) {
            case 3 -> 403;
            case 4 -> 404;
            case 5, 8, 9 -> 409;
            default -> 0;
        };
    }

    private static String text(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }
}
