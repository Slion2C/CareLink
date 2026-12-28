package com.carelink.inpatient.infrastructure.security;

/**
 * 当前请求线程的登录用户 Authorization: Bearer 令牌上下文，仅用于向余组 /api/v1/** 透传。
 * 严格按请求线程隔离，拦截器/过滤器必须及时清理；本类不打印任何日志。
 */
public final class BearerTokenContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private BearerTokenContext() {
    }

    public static void set(String authorization) {
        if (authorization == null) {
            CURRENT.remove();
            return;
        }
        String trimmed = authorization.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)
                && !trimmed.substring(7).trim().isEmpty()) {
            CURRENT.set(trimmed);
        } else {
            CURRENT.remove();
        }
    }

    public static String current() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
