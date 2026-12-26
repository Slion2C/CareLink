package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.interfaces.rest.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 内部面（/internal/**）守卫：
 * 1. 内部 AI 工具入口（/internal/inpatient/v1/ai/tools/**）默认关闭，
 *    仅 carelink.integration.ai-tool-enabled=true（演示 profile）时开放；
 * 2. 配置了内部服务密钥时，所有 /internal/** 请求必须携带与出站一致的
 *    X-Internal-Service-Secret 头且与配置一致（常量时间比较），否则 401。
 * 未配置密钥时不强制该头（本地演示靠 JWT/网关身份），joint 模式启动校验保证密钥必填。
 */
public class InternalServiceGuardFilter extends OncePerRequestFilter {

    public static final String HEADER_SERVICE_SECRET = "X-Internal-Service-Secret";
    private static final String INTERNAL_PREFIX = "/internal/";
    private static final String AI_TOOL_PREFIX = "/internal/inpatient/v1/ai/tools";

    private final String serviceSecret;
    private final boolean aiToolEnabled;
    private final ObjectMapper objectMapper;

    public InternalServiceGuardFilter(String serviceSecret, boolean aiToolEnabled, ObjectMapper objectMapper) {
        this.serviceSecret = serviceSecret == null ? "" : serviceSecret.trim();
        this.aiToolEnabled = aiToolEnabled;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        String path = requestPath(request);
        if (!path.startsWith(INTERNAL_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }
        if (path.startsWith(AI_TOOL_PREFIX) && !aiToolEnabled) {
            writeError(response, ErrorCode.FORBIDDEN, "内部工具入口未启用");
            return;
        }
        if (!serviceSecret.isEmpty() && !secretMatches(request.getHeader(HEADER_SERVICE_SECRET))) {
            writeError(response, ErrorCode.UNAUTHORIZED, "内部服务鉴权失败");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean secretMatches(String provided) {
        byte[] expected = serviceSecret.getBytes(StandardCharsets.UTF_8);
        byte[] actual = provided == null ? new byte[0] : provided.trim().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private void writeError(HttpServletResponse response, ErrorCode errorCode, String message) throws IOException {
        response.setStatus(errorCode.getHttpStatus().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(
                response.getWriter(),
                ApiResponse.error(errorCode, message, TraceContext.currentTraceId())
        );
    }
}
