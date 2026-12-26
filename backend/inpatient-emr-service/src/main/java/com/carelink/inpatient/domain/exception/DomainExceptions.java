package com.carelink.inpatient.domain.exception;

/**
 * 住院域标准异常集合（对齐交接文档 3.7.3 与联合错误码 50001~50012）。
 */
public final class DomainExceptions {

    private DomainExceptions() {
    }

    public static class DomainException extends InpatientException {
        public DomainException(ErrorCode errorCode, String message) {
            super(errorCode, message);
        }
    }

    public static class StateConflictException extends DomainException {
        public StateConflictException(String message) {
            super(ErrorCode.STATE_CONFLICT, message);
        }
    }

    public static class ConcurrencyConflictException extends DomainException {
        public ConcurrencyConflictException(ErrorCode errorCode, String message) {
            super(errorCode, message);
        }

        public static ConcurrencyConflictException bedConflict(String message) {
            return new ConcurrencyConflictException(ErrorCode.BED_CONFLICT, message);
        }

        public static ConcurrencyConflictException versionConflict(String message) {
            return new ConcurrencyConflictException(ErrorCode.VERSION_CONFLICT, message);
        }
    }

    public static class ConfirmationRequiredException extends DomainException {
        public ConfirmationRequiredException(String message) {
            super(ErrorCode.CONFIRMATION_REQUIRED, message);
        }
    }

    public static class ValidationException extends DomainException {
        public ValidationException(String message) {
            super(ErrorCode.INVALID_PARAMETER, message);
        }
    }

    public static class ResourceNotFoundException extends InpatientException {
        public ResourceNotFoundException(String message) {
            super(ErrorCode.NOT_FOUND, message);
        }
    }

    public static class AccessDeniedForResourceException extends InpatientException {
        public AccessDeniedForResourceException(String message) {
            super(ErrorCode.FORBIDDEN, message);
        }
    }

    public static class AiOutputValidationException extends InpatientException {
        public AiOutputValidationException(String message) {
            super(ErrorCode.AI_OUTPUT_INVALID, message);
        }
    }

    /** 出站内部服务鉴权失败（上游 401）：与用户未登录区分语义，但同为 401，不伪装成 424。 */
    public static class ServiceAuthException extends InpatientException {
        public ServiceAuthException(String message) {
            super(ErrorCode.UNAUTHORIZED, message);
        }
    }

    public static class ExternalServiceException extends InpatientException {
        public ExternalServiceException(String message, Throwable cause) {
            super(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE, message, cause);
        }

        public ExternalServiceException(String message) {
            super(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE, message);
        }
    }

    public static class IdempotencyConflictException extends InpatientException {
        public IdempotencyConflictException(String message) {
            super(ErrorCode.IDEMPOTENCY_CONFLICT, message);
        }
    }
}
