package com.carelink.inpatient.domain.exception;

import org.springframework.http.HttpStatus;

/**
 * 余沈联合设计（v1.3）沈组统一整数业务错误码（50001~50012）。
 * 日志中可附加 legacyCode（原 IP-*）便于排查，HTTP JSON 响应仅返回整数 code。
 */
public enum ErrorCode {
    INVALID_PARAMETER(50001, HttpStatus.BAD_REQUEST, "IP-400-001", "参数缺失或格式错误"),
    UNAUTHORIZED(50002, HttpStatus.UNAUTHORIZED, "IP-401-001", "登录状态已失效，请重新登录"),
    FORBIDDEN(50003, HttpStatus.FORBIDDEN, "IP-403-001", "无权限、越权或数据范围不符"),
    NOT_FOUND(50004, HttpStatus.NOT_FOUND, "IP-404-001", "资源不存在"),
    STATE_CONFLICT(50005, HttpStatus.CONFLICT, "IP-409-001", "状态冲突，当前状态不允许该动作"),
    BED_CONFLICT(50006, HttpStatus.CONFLICT, "IP-409-002", "床位被占用或预留冲突"),
    VERSION_CONFLICT(50007, HttpStatus.CONFLICT, "IP-409-003", "版本冲突，请拉取最新版本后重试"),
    IDEMPOTENCY_CONFLICT(50008, HttpStatus.CONFLICT, "IP-409-004", "检测到重复提交且内容已变化，请刷新页面后重新操作"),
    AI_OUTPUT_INVALID(50009, HttpStatus.UNPROCESSABLE_ENTITY, "IP-422-001", "AI 生成结果未通过临床规范校验，请重试或改用手工录入"),
    EXTERNAL_DEPENDENCY_UNAVAILABLE(50010, HttpStatus.FAILED_DEPENDENCY, "IP-424-001", "外部依赖服务暂不可用"),
    CONFIRMATION_REQUIRED(50011, HttpStatus.TOO_EARLY, "IP-425-001", "操作确认已失效或已过期，请重新发起确认"),
    INTERNAL_ERROR(50012, HttpStatus.INTERNAL_SERVER_ERROR, "IP-500-001", "系统内部错误");

    private final int code;
    private final HttpStatus httpStatus;
    private final String legacyCode;
    private final String defaultMessage;

    ErrorCode(int code, HttpStatus httpStatus, String legacyCode, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.legacyCode = legacyCode;
        this.defaultMessage = defaultMessage;
    }

    public int getCode() {
        return code;
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }

    public String getLegacyCode() {
        return legacyCode;
    }

    public String getDefaultMessage() {
        return defaultMessage;
    }
}
