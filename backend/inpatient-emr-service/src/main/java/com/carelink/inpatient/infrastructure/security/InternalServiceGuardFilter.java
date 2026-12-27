package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.interfaces.rest.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 内部面（/internal/**）守卫：
 * 1. 内部 AI 工具入口（/internal/inpatient/v1/ai/tools/**）默认关闭，
 *    仅 carelink.integration.ai-tool-enabled=true（演示 profile）时开放；
 * 2. 所有 /internal/** 请求必须携带与出站一致的 X-Internal-Service-Secret 头
 *    且与配置的内部服务密钥一致（常量时间比较），否则 401；
 * 3. fail-closed：未配置内部服务密钥时默认强制校验失败（401），不再放行。
 *    仅显式 allowWithoutSecret（test profile，或 local/dev profile + 演示登录 +
 *    local-stub 的本地演示组合，由 SecurityConfig 判定）时才允许无密钥头通过，
 *    且下游仍执行 JWT/服务 scope 校验。joint 模式启动校验保证密钥必填；
 * 4. 可选 HMAC 签名模式（carelink.integration.internal-hmac-enabled，默认关）：
 *    开启时在密钥头之外强制校验 X-Internal-Timestamp + X-Internal-Signature
 *    （HMAC-SHA256，规范串见 {@link InternalHmacSigner}，时间窗默认 300 秒防重放）；
 *    关闭时兼容既有仅密钥头联调，不校验签名头。沈组出站 Feign 始终附带签名头，
 *    对方开启验签即可直接切换，无需沈组再改代码。
 */
public class InternalServiceGuardFilter extends OncePerRequestFilter {

    public static final String HEADER_SERVICE_SECRET = "X-Internal-Service-Secret";
    public static final String HEADER_SERVICE_ID = "X-Internal-Service-Id";
    private static final String INTERNAL_PREFIX = "/internal/";
    private static final String AI_TOOL_PREFIX = "/internal/inpatient/v1/ai/tools";

    private final String serviceSecret;
    private final boolean aiToolEnabled;
    private final boolean allowWithoutSecret;
    private final boolean hmacEnabled;
    private final long hmacWindowSeconds;
    private final java.time.Clock clock;
    private final ObjectMapper objectMapper;

    /** 默认 fail-closed：未配置密钥时内部端点一律 401。 */
    public InternalServiceGuardFilter(String serviceSecret, boolean aiToolEnabled, ObjectMapper objectMapper) {
        this(serviceSecret, aiToolEnabled, false, objectMapper);
    }

    public InternalServiceGuardFilter(
            String serviceSecret, boolean aiToolEnabled, boolean allowWithoutSecret, ObjectMapper objectMapper) {
        this(serviceSecret, aiToolEnabled, allowWithoutSecret, false,
                InternalHmacSigner.DEFAULT_WINDOW_SECONDS, java.time.Clock.systemUTC(), objectMapper);
    }

    public InternalServiceGuardFilter(
            String serviceSecret,
            boolean aiToolEnabled,
            boolean allowWithoutSecret,
            boolean hmacEnabled,
            long hmacWindowSeconds,
            java.time.Clock clock,
            ObjectMapper objectMapper
    ) {
        this.serviceSecret = serviceSecret == null ? "" : serviceSecret.trim();
        this.aiToolEnabled = aiToolEnabled;
        this.allowWithoutSecret = allowWithoutSecret;
        this.hmacEnabled = hmacEnabled;
        this.hmacWindowSeconds = hmacWindowSeconds < 1
                ? InternalHmacSigner.DEFAULT_WINDOW_SECONDS : Math.min(hmacWindowSeconds, 3600L);
        this.clock = clock == null ? java.time.Clock.systemUTC() : clock;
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
        if (serviceSecret.isEmpty()) {
            if (!allowWithoutSecret || hmacEnabled) {
                // HMAC 开启时无共享密钥无法验签，一律 fail-closed（启动校验亦拦截该组合）。
                writeError(response, ErrorCode.UNAUTHORIZED,
                        "内部服务未配置密钥（CARELINK_INTERNAL_SERVICE_SECRET），内部端点拒绝访问");
                return;
            }
        } else if (!secretMatches(request.getHeader(HEADER_SERVICE_SECRET))) {
            writeError(response, ErrorCode.UNAUTHORIZED, "内部服务鉴权失败");
            return;
        }
        if (hmacEnabled) {
            // 验签需原始 body：缓存后透传下游，避免控制器读不到请求体。
            CachedBodyRequest cached = new CachedBodyRequest(request);
            String pathWithQuery = path + (request.getQueryString() == null
                    ? "" : "?" + request.getQueryString());
            boolean verified = InternalHmacSigner.verify(
                    serviceSecret,
                    request.getMethod(),
                    pathWithQuery,
                    request.getHeader(InternalHmacSigner.HEADER_TIMESTAMP),
                    request.getHeader(HEADER_SERVICE_ID),
                    cached.body(),
                    request.getHeader(InternalHmacSigner.HEADER_SIGNATURE),
                    clock.instant().getEpochSecond(),
                    hmacWindowSeconds);
            if (!verified) {
                writeError(response, ErrorCode.UNAUTHORIZED, "内部服务签名校验失败");
                return;
            }
            filterChain.doFilter(cached, response);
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

    /** 验签时缓存原始请求体并允许下游重复读取。 */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request) throws IOException {
            super(request);
            this.body = request.getInputStream().readAllBytes();
        }

        byte[] body() {
            return body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] bytes, int offset, int length) {
                    return input.read(bytes, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new IllegalStateException("不支持异步读取内部请求体");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            java.nio.charset.Charset charset = encoding == null
                    ? StandardCharsets.UTF_8 : java.nio.charset.Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(
                    new ByteArrayInputStream(body), charset));
        }
    }
}
