package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.ErrorCode;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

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
 *    对方开启验签即可直接切换，无需沈组再改代码；
 * 5. 服务令牌合成身份（carelink.integration.service-token-actor-enabled，默认关）：
 *    开启且凭据校验通过时，为 /internal/** 合成最小权限服务 actor
 *    （EXAM_DOCTOR，无 ADMIN、无签字/核对权、无病区范围），使只带服务令牌、
 *    无用户 JWT 的跨组调用可达内部接口并通过下游 staff/scope 校验；
 *    已有 JWT 身份时不覆盖。调用方身份与 scope 只由凭据决定，不信任自报的
 *    X-Internal-Service-Id（该头仅参与 HMAC 规范串，不决定 actor，审计记
 *    service:yu / service:li / service:legacy / service:internal-secret）：
 *    余组入站令牌（CARELINK_YU_INBOUND_TOKEN）仅病历/过敏读 + 开放只读 scope；
 *    李组入站令牌（CARELINK_LI_INBOUND_TOKEN）仅检查/处方回调读写 scope
 *    （shen.exam:read/write、shen.rx:read/write，覆盖检查签到/执行回写与
 *    处方签到/药房状态回调的下游 scope 校验，无病历读；仅当
 *    CARELINK_LI_EMR_READ_ENABLED=true 显式开启时追加病历/过敏只读
 *    shen.emr:read + inpatient.emr:read，不新增写权限，默认关）；
 *    旧共用入站令牌（CARELINK_INBOUND_SERVICE_TOKEN）与共享内部密钥头
 *    （X-Internal-Service-Secret，或值等于内部密钥的 X-Service-Token）保留
 *    兼容但 scope 收窄为只读（无 exam/rx 写），写回调须改用李组独立令牌。
 *    同一开关下 /open/inpatient/v1/** 只读（GET）仅对持有开放只读 scope 的
 *    调用方（余组/旧令牌/共享密钥；李组仅病历只读开关开启后凭
 *    inpatient.emr:read）合成身份，否则李组令牌 403（下游病区
 *    范围校验仍生效，合成 actor 无病区范围）；/api/inpatient/v1/** 仅白名单
 *    只读端点（health、bed-availability，后者还须 inpatient.bed:read scope）
 *    可合成身份，其余 /api GET（配置类等 staff 端点）带服务凭据一律 403
 *    拒绝合成 actor，写操作不合成、仍须用户 JWT。带了服务凭据头但校验
 *    失败一律 401，不带凭据的请求不受影响；开关关闭时不合成身份，
 *    只带令牌的请求在下游鉴权处 401（既有行为）。
 * 6. HMAC 与服务令牌合成身份互斥：HMAC 验签以三组共享内部密钥为签名密钥，
 *    只带本组入站令牌的调用方无从签名、身份亦无法按令牌区分，故
 *    CARELINK_INTERNAL_HMAC_ENABLED 与
 *    CARELINK_INTERNAL_SERVICE_TOKEN_ACTOR_ENABLED 不得同时开启，
 *    由 StartupSecretValidator 启动时 fail-closed 拒绝并点名二者；
 *    联调须二选一（HMAC 共享密钥模式走用户 JWT，或按调用方令牌合成 actor）。
 */
public class InternalServiceGuardFilter extends OncePerRequestFilter {

    public static final String HEADER_SERVICE_SECRET = "X-Internal-Service-Secret";
    public static final String HEADER_SERVICE_ID = "X-Internal-Service-Id";
    public static final String HEADER_SERVICE_TOKEN = "X-Service-Token";
    private static final String INTERNAL_PREFIX = "/internal/";
    private static final String AI_TOOL_PREFIX = "/internal/inpatient/v1/ai/tools";
    private static final String API_PREFIX = "/api/inpatient/v1/";
    private static final String OPEN_PREFIX = "/open/inpatient/v1/";
    public static final String AUTH_SOURCE_SERVICE_TOKEN = "SERVICE_TOKEN";
    /** 余组调用方 scope：病历/过敏读（SH-EMR-01～03）+ 开放只读共享，无任何写 scope。 */
    public static final Set<String> YU_ACTOR_SCOPES = Set.of(
            "shen.emr:read", "inpatient.emr:read",
            "inpatient:read", "inpatient.bed:read",
            "inpatient.order:read", "inpatient.workload:read");
    /** 李组调用方 scope：检查/处方回调读写（SH-EXAM/SH-RX 回调），无病历读、无开放只读。 */
    public static final Set<String> LI_ACTOR_SCOPES = Set.of(
            "shen.exam:read", "shen.exam:write",
            "shen.rx:read", "shen.rx:write");
    /**
     * 李组病历只读开关（carelink.integration.li-emr-read-enabled，默认关）开启时
     * 李组 scope 在回调读写之外追加病历/过敏只读（与余组同名 scope），无任何
     * 新增写权限；审计仍记 service:li。关闭时李组 scope 与现状完全一致。
     */
    public static final Set<String> LI_ACTOR_SCOPES_WITH_EMR_READ = Set.of(
            "shen.exam:read", "shen.exam:write",
            "shen.rx:read", "shen.rx:write",
            "shen.emr:read", "inpatient.emr:read");
    /**
     * 旧共用入站令牌与共享内部密钥的收窄 scope：只读兼容（病历/检查/处方读
     * + 开放只读），不含 exam/rx 写；写回调须使用李组独立入站令牌。
     */
    public static final Set<String> LEGACY_ACTOR_SCOPES = Set.of(
            "shen.emr:read", "inpatient.emr:read",
            "shen.exam:read", "shen.rx:read",
            "inpatient:read", "inpatient.bed:read",
            "inpatient.order:read", "inpatient.workload:read");
    /** 兼容旧引用名：即收窄后的旧共用凭据 scope，不再是全量 scope。 */
    public static final Set<String> SERVICE_ACTOR_SCOPES = LEGACY_ACTOR_SCOPES;
    /** /open 只读所需 scope 集合（任一命中才合成身份，下游再按端点精确校验）。 */
    private static final Set<String> OPEN_READ_SCOPES = Set.of(
            "inpatient:read", "inpatient.bed:read",
            "inpatient.order:read", "inpatient.workload:read", "inpatient.emr:read");
    /**
     * /api 面合成 actor 白名单：仅明确只读端点前缀（段边界匹配），
     * requiredScope 为 null 表示任意有效调用方凭据均可（health 本就公开）。
     * 白名单外 /api GET（config 等配置类 staff 端点）拒绝合成 actor（403）。
     */
    private record ApiWhitelistEntry(String prefix, String requiredScope) {
    }

    private static final java.util.List<ApiWhitelistEntry> API_READ_ONLY_WHITELIST = java.util.List.of(
            new ApiWhitelistEntry("/api/inpatient/v1/health", null),
            new ApiWhitelistEntry("/api/inpatient/v1/bed-availability", "inpatient.bed:read"));

    /** 调用方身份：只由命中的凭据决定，id 进入审计 userId（service:&lt;id&gt;）。 */
    private enum Caller {
        YU("yu", YU_ACTOR_SCOPES),
        LI("li", LI_ACTOR_SCOPES),
        LEGACY("legacy", LEGACY_ACTOR_SCOPES),
        INTERNAL_SECRET("internal-secret", LEGACY_ACTOR_SCOPES);

        private final String id;
        private final Set<String> scopes;

        Caller(String id, Set<String> scopes) {
            this.id = id;
            this.scopes = scopes;
        }
    }

    private final String serviceSecret;
    private final boolean aiToolEnabled;
    private final boolean allowWithoutSecret;
    private final boolean acceptServiceToken;
    private final String inboundServiceToken;
    private final String yuInboundToken;
    private final String liInboundToken;
    private final boolean serviceTokenActorEnabled;
    private final boolean liEmrReadEnabled;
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
        this(serviceSecret, aiToolEnabled, allowWithoutSecret, true, null,
                hmacEnabled, hmacWindowSeconds, clock, objectMapper);
    }

    /**
     * acceptServiceToken 开启（默认）时入站同时接受 X-Service-Token：值须等于内部服务
     * 密钥或单独配置的 inboundServiceToken（沈组分配给调用方的凭据）；关闭则仅认
     * X-Internal-Service-Secret。两种头任一通过即可，HMAC 开启时仍强制验签。
     */
    public InternalServiceGuardFilter(
            String serviceSecret,
            boolean aiToolEnabled,
            boolean allowWithoutSecret,
            boolean acceptServiceToken,
            String inboundServiceToken,
            boolean hmacEnabled,
            long hmacWindowSeconds,
            java.time.Clock clock,
            ObjectMapper objectMapper
    ) {
        this(serviceSecret, aiToolEnabled, allowWithoutSecret, acceptServiceToken,
                inboundServiceToken, false, hmacEnabled, hmacWindowSeconds, clock, objectMapper);
    }

    /**
     * serviceTokenActorEnabled 开启时，凭据校验通过后合成最小权限服务 actor
     * （见类注释第 5 点）；默认关，关闭时只带令牌的请求下游 401。
     * 未配置余/李独立入站令牌时仅旧共用令牌/共享密钥可达（收窄只读 scope）。
     */
    public InternalServiceGuardFilter(
            String serviceSecret,
            boolean aiToolEnabled,
            boolean allowWithoutSecret,
            boolean acceptServiceToken,
            String inboundServiceToken,
            boolean serviceTokenActorEnabled,
            boolean hmacEnabled,
            long hmacWindowSeconds,
            java.time.Clock clock,
            ObjectMapper objectMapper
    ) {
        this(serviceSecret, aiToolEnabled, allowWithoutSecret, acceptServiceToken,
                inboundServiceToken, null, null, serviceTokenActorEnabled,
                hmacEnabled, hmacWindowSeconds, clock, objectMapper);
    }

    /**
     * 按调用方拆分入站凭据：yuInboundToken（CARELINK_YU_INBOUND_TOKEN，沈组
     * 分配给余组）与 liInboundToken（CARELINK_LI_INBOUND_TOKEN，沈组分配给
     * 李组）各自合成对应 scope 的 actor；inboundServiceToken 为旧共用令牌，
     * 保留兼容但 scope 收窄为只读。各凭据值不得相同（启动校验拒绝重复值，
     * 否则调用方身份不可区分）。
     */
    public InternalServiceGuardFilter(
            String serviceSecret,
            boolean aiToolEnabled,
            boolean allowWithoutSecret,
            boolean acceptServiceToken,
            String inboundServiceToken,
            String yuInboundToken,
            String liInboundToken,
            boolean serviceTokenActorEnabled,
            boolean hmacEnabled,
            long hmacWindowSeconds,
            java.time.Clock clock,
            ObjectMapper objectMapper
    ) {
        this(serviceSecret, aiToolEnabled, allowWithoutSecret, acceptServiceToken,
                inboundServiceToken, yuInboundToken, liInboundToken,
                serviceTokenActorEnabled, false,
                hmacEnabled, hmacWindowSeconds, clock, objectMapper);
    }

    /**
     * liEmrReadEnabled 开启时李组调用方 scope 追加病历/过敏只读
     * （shen.emr:read + inpatient.emr:read，见 LI_ACTOR_SCOPES_WITH_EMR_READ），
     * 默认关；其余调用方 scope 不受影响，不新增任何写权限。
     */
    public InternalServiceGuardFilter(
            String serviceSecret,
            boolean aiToolEnabled,
            boolean allowWithoutSecret,
            boolean acceptServiceToken,
            String inboundServiceToken,
            String yuInboundToken,
            String liInboundToken,
            boolean serviceTokenActorEnabled,
            boolean liEmrReadEnabled,
            boolean hmacEnabled,
            long hmacWindowSeconds,
            java.time.Clock clock,
            ObjectMapper objectMapper
    ) {
        this.serviceSecret = serviceSecret == null ? "" : serviceSecret.trim();
        this.aiToolEnabled = aiToolEnabled;
        this.allowWithoutSecret = allowWithoutSecret;
        this.acceptServiceToken = acceptServiceToken;
        this.inboundServiceToken = inboundServiceToken == null ? "" : inboundServiceToken.trim();
        this.yuInboundToken = yuInboundToken == null ? "" : yuInboundToken.trim();
        this.liInboundToken = liInboundToken == null ? "" : liInboundToken.trim();
        this.serviceTokenActorEnabled = serviceTokenActorEnabled;
        this.liEmrReadEnabled = liEmrReadEnabled;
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
            handleServiceTokenReadOnly(request, response, filterChain, path);
            return;
        }
        if (path.startsWith(AI_TOOL_PREFIX) && !aiToolEnabled) {
            writeError(response, ErrorCode.FORBIDDEN, "内部工具入口未启用");
            return;
        }
        Caller caller = resolveCaller(request);
        if (serviceSecret.isEmpty()) {
            if (!allowWithoutSecret || hmacEnabled) {
                // HMAC 开启时无共享密钥无法验签，一律 fail-closed（启动校验亦拦截该组合）。
                writeError(response, ErrorCode.UNAUTHORIZED,
                        "内部服务未配置密钥（CARELINK_INTERNAL_SERVICE_SECRET），内部端点拒绝访问");
                return;
            }
        } else if (caller == null) {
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
            // HMAC 与合成 actor 互斥（启动校验拒绝同开，见类注释第 6 点）：
            // 此处 caller 仅作凭据已校验标记，actor 开关开启时才合成。
            if (caller != null) {
                synthesizeServiceActor(caller);
            }
            filterChain.doFilter(cached, response);
            return;
        }
        if (caller != null) {
            synthesizeServiceActor(caller);
        }
        filterChain.doFilter(request, response);
    }

    /**
     * 按凭据解析调用方（身份与 scope 的唯一依据，不看自报 serviceId）：
     * X-Service-Token 依次匹配余组/李组独立入站令牌、旧共用入站令牌、
     * 内部服务密钥；X-Internal-Service-Secret 匹配内部服务密钥。
     * acceptServiceToken 关闭时 X-Service-Token 一律不认，仅认密钥头。
     * 无任一凭据命中返回 null。各凭据值重复配置由启动校验拒绝，
     * 此处顺序仅为确定性兜底。
     */
    private Caller resolveCaller(HttpServletRequest request) {
        if (acceptServiceToken) {
            String token = request.getHeader(HEADER_SERVICE_TOKEN);
            if (token != null && !token.isBlank()) {
                String provided = token.trim();
                if (!yuInboundToken.isEmpty() && constantTimeEquals(yuInboundToken, provided)) {
                    return Caller.YU;
                }
                if (!liInboundToken.isEmpty() && constantTimeEquals(liInboundToken, provided)) {
                    return Caller.LI;
                }
                if (!inboundServiceToken.isEmpty()
                        && constantTimeEquals(inboundServiceToken, provided)) {
                    return Caller.LEGACY;
                }
                if (!serviceSecret.isEmpty() && constantTimeEquals(serviceSecret, provided)) {
                    return Caller.INTERNAL_SECRET;
                }
            }
        }
        String secret = request.getHeader(HEADER_SERVICE_SECRET);
        if (!serviceSecret.isEmpty() && secret != null && !secret.isBlank()
                && constantTimeEquals(serviceSecret, secret.trim())) {
            return Caller.INTERNAL_SECRET;
        }
        return null;
    }

    /**
     * /api 与 /open 只读面：开关开启且请求显式携带服务凭据头时校验之，
     * 凭据无效 401；不带凭据原样放行（走 JWT）。有效凭据仅在以下情形
     * 合成 actor：/open GET 且调用方持有开放只读 scope；/api GET 且命中
     * 白名单只读端点并持有其所需 scope。白名单外 /api GET 与无开放 scope
     * 的 /open GET 一律 403 拒绝合成 actor（配置类 staff 端点不可达）；
     * 写操作不合成、原样放行由下游 JWT 鉴权拒绝。已有用户身份或携带
     * Bearer JWT 时不合成、不拒绝，由 JWT 身份决定（无效服务凭据仍 401）。
     */
    private void handleServiceTokenReadOnly(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            String path
    ) throws ServletException, IOException {
        boolean serviceSurface = path.startsWith(API_PREFIX) || path.startsWith(OPEN_PREFIX);
        boolean credentialPresented = request.getHeader(HEADER_SERVICE_TOKEN) != null
                || request.getHeader(HEADER_SERVICE_SECRET) != null;
        if (!serviceTokenActorEnabled || !serviceSurface || !credentialPresented) {
            filterChain.doFilter(request, response);
            return;
        }
        Caller caller = resolveCaller(request);
        if (caller == null) {
            writeError(response, ErrorCode.UNAUTHORIZED, "内部服务鉴权失败");
            return;
        }
        if (hasExistingActor() || hasBearerToken(request)
                || !"GET".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }
        if (path.startsWith(OPEN_PREFIX)) {
            if (effectiveScopes(caller).stream().noneMatch(OPEN_READ_SCOPES::contains)) {
                writeError(response, ErrorCode.FORBIDDEN,
                        "服务凭据无开放只读 scope，拒绝合成服务身份");
                return;
            }
            synthesizeServiceActor(caller);
            filterChain.doFilter(request, response);
            return;
        }
        ApiWhitelistEntry entry = API_READ_ONLY_WHITELIST.stream()
                .filter(candidate -> path.equals(candidate.prefix())
                        || path.startsWith(candidate.prefix() + "/"))
                .findFirst()
                .orElse(null);
        if (entry == null) {
            writeError(response, ErrorCode.FORBIDDEN,
                    "服务凭据仅可访问白名单只读端点，拒绝合成服务身份");
            return;
        }
        if (entry.requiredScope() != null && !effectiveScopes(caller).contains(entry.requiredScope())) {
            writeError(response, ErrorCode.FORBIDDEN,
                    "服务凭据缺少只读端点所需 scope，拒绝合成服务身份");
            return;
        }
        synthesizeServiceActor(caller);
        filterChain.doFilter(request, response);
    }

    /** 调用方有效 scope：仅李组受病历只读开关影响，其余与凭据固定 scope 一致。 */
    private Set<String> effectiveScopes(Caller caller) {
        if (caller == Caller.LI && liEmrReadEnabled) {
            return LI_ACTOR_SCOPES_WITH_EMR_READ;
        }
        return caller.scopes;
    }

    private static boolean hasExistingActor() {
        return SecurityContextHolder.getContext().getAuthentication()
                instanceof ActorAuthenticationToken existing && existing.isAuthenticated();
    }

    private static boolean hasBearerToken(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        return authorization != null
                && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                && !authorization.substring(7).isBlank();
    }

    /**
     * 合成最小权限服务身份：EXAM_DOCTOR（staff、无临床签字/医嘱核对权、
     * 无病区与科室范围，病区数据仍被 ClinicalAccess 拒绝）+ 调用方 scope。
     * userId/username 只记凭据决定的调用方（审计可区分余/李/旧令牌/共享
     * 密钥），不采用自报 X-Internal-Service-Id。已有用户 JWT 身份时不
     * 覆盖；开关关闭时不合成。
     */
    private void synthesizeServiceActor(Caller caller) {
        if (!serviceTokenActorEnabled || caller == null || hasExistingActor()) {
            return;
        }
        AuthenticatedActor actor = new AuthenticatedActor(
                "service:" + caller.id,
                caller.id,
                Set.of(RoleCode.EXAM_DOCTOR),
                Set.of(),
                null,
                AUTH_SOURCE_SERVICE_TOKEN,
                effectiveScopes(caller),
                null);
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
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
        SecurityErrorResponseWriter.write(
                response, objectMapper, errorCode, message, TraceContext.currentTraceId());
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
