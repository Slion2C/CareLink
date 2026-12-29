package com.carelink.inpatient.infrastructure.cache;

import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 全仓基础限流：固定窗口，actor + IP 双维度，Redis 计数优先、进程内计数兜底。
 *
 * <ul>
 *   <li>范围：/api/** 与 /open/**。/internal/**（服务密钥保护的跨组调用）、
 *       /actuator/** 与健康检查、OPTIONS 预检不限流，避免误伤联调与探活。</li>
 *   <li>分档：普通请求 actor/ip 双限；登录（演示签发/真实代理）按 IP 收紧；AI 对话/生成按 actor 收紧。</li>
 *   <li>Redis 不可用时降级为进程内固定窗口（单实例仍有效，多实例各算各的），不放行失控也不崩。</li>
 *   <li>超限返回 HTTP 429 + Retry-After + 中文友好提示。业务码空间 50001~50012 为跨组契约，
 *       429 暂以 code=429 镜像 HTTP 状态，待三组确认后再分配正式业务码。</li>
 * </ul>
 *
 * <p>挂载位置在 JWT 认证过滤器之后（见 SecurityConfig），故 actor 维度可读 SecurityContext；
 * 未登录请求只受 IP 维度约束。
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final CacheGateway cacheGateway;
    private final RateLimitProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry; // 可为 null

    /** 本地兜底计数：key -> {窗口序号, 计数}；窗口滚动时整表清理过期项。 */
    private final ConcurrentHashMap<String, long[]> localWindows = new ConcurrentHashMap<>();
    private final AtomicLong localWindowEpoch = new AtomicLong(-1);

    public RateLimitFilter(CacheGateway cacheGateway, RateLimitProperties properties,
                           ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.cacheGateway = cacheGateway;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        if (!properties.isEnabled() || "OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String uri = request.getRequestURI();
        return !(uri.startsWith("/api/") || uri.startsWith("/open/"))
                || uri.equals("/api/inpatient/v1/health");
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        String ip = clientIp(request);
        Optional<String> actorId = ActorContext.currentActor().map(actor -> actor.userId());

        // 分档判定顺序：登录令牌（IP 收紧）> AI（actor 收紧）> 普通双维度。
        // 演示登录签发与真实登录代理同档按 IP 收紧，防账号密码爆破。
        if (uri.equals("/api/inpatient/v1/demo-auth/token")
                || uri.equals("/api/inpatient/v1/auth/login")
                || uri.equals("/api/inpatient/v1/auth/callback")) {
            if (rejectIfOver(response, "auth-token-ip", ip, properties.getAuthTokenIpLimit())) {
                return;
            }
        } else if (isAiEndpoint(uri) && actorId.isPresent()) {
            if (rejectIfOver(response, "ai-actor", actorId.get(), properties.getAiActorLimit())) {
                return;
            }
            if (rejectIfOver(response, "ip", ip, properties.getIpLimit())) {
                return;
            }
        } else {
            if (actorId.isPresent()
                    && rejectIfOver(response, "actor", actorId.get(), properties.getActorLimit())) {
                return;
            }
            if (rejectIfOver(response, "ip", ip, properties.getIpLimit())) {
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private boolean isAiEndpoint(String uri) {
        return uri.startsWith("/api/inpatient/v1/ai/assistant/chat")
                || uri.contains("/ai-generations")
                || uri.contains("/ai/consultations");
    }

    /** 计数并判断是否超限；超限写 429 并返回 true。limit<=0 视为该档关闭。 */
    private boolean rejectIfOver(HttpServletResponse response, String tier, String subject, int limit)
            throws IOException {
        if (limit <= 0 || subject == null || subject.isBlank()) {
            return false;
        }
        CacheGateway.WindowCount count = cacheGateway
                .incrementWindow(tier, subject, properties.getWindow())
                .orElseGet(() -> localIncrement(tier, subject));
        if (count.count() <= limit) {
            return false;
        }
        if (meterRegistry != null) {
            meterRegistry.counter("carelink.ratelimit.rejected", "tier", tier).increment();
        }
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(count.retryAfterSeconds()));
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        // 手工组装统一响应 JSON，避免 infrastructure 反向依赖 interfaces（架构冻结规则）。
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("code", 429);
        body.put("message", "请求过于频繁，请稍后再试");
        body.put("data", null);
        body.put("traceId", TraceContext.currentTraceId());
        body.put("timestamp", OffsetDateTime.now(ZoneOffset.UTC).toString());
        objectMapper.writeValue(response.getWriter(), body);
        return true;
    }

    private CacheGateway.WindowCount localIncrement(String tier, String subject) {
        long windowMs = Math.max(1_000L, properties.getWindow().toMillis());
        long now = System.currentTimeMillis();
        long epoch = now / windowMs;
        if (localWindowEpoch.getAndSet(epoch) != epoch) {
            // 窗口滚动：清掉旧窗口计数，防 map 无界增长。
            localWindows.entrySet().removeIf(entry -> entry.getValue()[0] != epoch);
        }
        long[] slot = localWindows.compute(tier + ":" + subject, (key, existing) -> {
            if (existing == null || existing[0] != epoch) {
                return new long[]{epoch, 1L};
            }
            existing[1]++;
            return existing;
        });
        long retryAfter = Math.max(1L, ((epoch + 1) * windowMs - now + 999) / 1000);
        return new CacheGateway.WindowCount(slot[1], retryAfter);
    }

    private String clientIp(HttpServletRequest request) {
        if (properties.isTrustForwardedFor()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    /** 单测可见：本地兜底计数表大小。 */
    int localWindowSize() {
        return localWindows.size();
    }
}
