package com.carelink.inpatient.infrastructure.config;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.cache.CacheGateway;
import com.carelink.inpatient.infrastructure.cache.RateLimitFilter;
import com.carelink.inpatient.infrastructure.cache.RateLimitProperties;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.carelink.inpatient.infrastructure.security.InpatientAuthenticationFilter;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.SecurityErrorResponseWriter;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationIsolationFilter;
import com.carelink.inpatient.infrastructure.security.YuJwtVerifier;
import com.carelink.inpatient.infrastructure.security.YuUserProfileResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.Authentication;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

import java.nio.charset.StandardCharsets;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties({SecurityProperties.class, BedProperties.class, EmrProperties.class})
public class SecurityConfig {

    @Bean
    public UserDetailsService userDetailsService() {
        return username -> {
            throw new UsernameNotFoundException("住院域不使用本地口令登录");
        };
    }

    @Bean
    public InpatientAuthenticationFilter inpatientAuthenticationFilter(
            JwtTokenService jwtTokenService,
            SecurityProperties securityProperties,
            ObjectMapper objectMapper,
            @Value("${carelink.metrics-token:}") String metricsToken,
            ObjectProvider<YuUserProfileResolver> yuUserProfileResolverProvider
    ) {
        YuJwtVerifier yuJwtVerifier = buildYuJwtVerifier(securityProperties.getYuJwtKey());
        YuUserProfileResolver yuUserProfileResolver = yuUserProfileResolverProvider.getIfAvailable();
        return new InpatientAuthenticationFilter(
                jwtTokenService, securityProperties, objectMapper, metricsToken,
                yuJwtVerifier, yuUserProfileResolver);
    }

    private static YuJwtVerifier buildYuJwtVerifier(String yuJwtKey) {
        if (yuJwtKey == null || yuJwtKey.isBlank()) {
            return new YuJwtVerifier("", java.time.Clock.systemUTC());
        }
        try {
            return new YuJwtVerifier(yuJwtKey, java.time.Clock.systemUTC());
        } catch (RuntimeException ex) {
            // 非法密钥由启动护栏拒绝；此处构造不可用验签器，桥接仅能由远端 /auth/me 复核。
            return new YuJwtVerifier("", java.time.Clock.systemUTC());
        }
    }

    @Bean
    public RateLimitFilter rateLimitFilter(
            CacheGateway cacheGateway,
            RateLimitProperties rateLimitProperties,
            ObjectMapper objectMapper,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry
    ) {
        return new RateLimitFilter(cacheGateway, rateLimitProperties, objectMapper, meterRegistry.getIfAvailable());
    }

    @Bean
    public FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(RateLimitFilter filter) {
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * actuator 非 health 端点（metrics/prometheus/info）鉴权：ADMIN 角色 JWT、内部服务密钥头、
     * 或 Prometheus 抓取令牌（Authorization: Bearer <CARELINK_METRICS_TOKEN>）三选一，不公开。
     */
    static AuthorizationDecision actuatorAccess(
            Supplier<Authentication> authentication,
            RequestAuthorizationContext context,
            String serviceSecret,
            String metricsToken
    ) {
        Authentication auth = authentication.get();
        boolean admin = auth != null && auth.isAuthenticated() && auth.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        if (admin) {
            return new AuthorizationDecision(true);
        }
        String expectedSecret = serviceSecret == null ? "" : serviceSecret.trim();
        String providedSecret = context.getRequest().getHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET);
        if (!expectedSecret.isEmpty() && providedSecret != null && MessageDigest.isEqual(
                expectedSecret.getBytes(StandardCharsets.UTF_8),
                providedSecret.trim().getBytes(StandardCharsets.UTF_8))) {
            return new AuthorizationDecision(true);
        }
        String expectedToken = metricsToken == null ? "" : metricsToken.trim();
        String authorization = context.getRequest().getHeader("Authorization");
        boolean tokenOk = !expectedToken.isEmpty() && authorization != null
                && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                && MessageDigest.isEqual(expectedToken.getBytes(StandardCharsets.UTF_8),
                        authorization.substring(7).trim().getBytes(StandardCharsets.UTF_8));
        return new AuthorizationDecision(tokenOk);
    }

    @Bean
    public FilterRegistrationBean<InpatientAuthenticationFilter> inpatientAuthenticationFilterRegistration(
            InpatientAuthenticationFilter filter
    ) {
        FilterRegistrationBean<InpatientAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public WorkstationIsolationFilter workstationIsolationFilter(ObjectMapper objectMapper) {
        return new WorkstationIsolationFilter(objectMapper);
    }

    @Bean
    public FilterRegistrationBean<WorkstationIsolationFilter> workstationIsolationFilterRegistration(
            WorkstationIsolationFilter filter
    ) {
        FilterRegistrationBean<WorkstationIsolationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public InternalServiceGuardFilter internalServiceGuardFilter(
            ObjectMapper objectMapper,
            Environment environment,
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret,
            @Value("${carelink.integration.ai-tool-enabled:false}") boolean aiToolEnabled,
            @Value("${carelink.integration.internal-hmac-enabled:false}") boolean hmacEnabled,
            @Value("${carelink.integration.internal-hmac-window-seconds:300}") long hmacWindowSeconds,
            @Value("${carelink.integration.accept-service-token:true}") boolean acceptServiceToken,
            @Value("${carelink.integration.inbound-service-token:}") String inboundServiceToken,
            @Value("${carelink.integration.yu-inbound-token:}") String yuInboundToken,
            @Value("${carelink.integration.li-inbound-token:}") String liInboundToken,
            @Value("${carelink.integration.service-token-actor-enabled:false}") boolean serviceTokenActorEnabled,
            @Value("${carelink.integration.li-emr-read-enabled:false}") boolean liEmrReadEnabled
    ) {
        return new InternalServiceGuardFilter(
                serviceSecret, aiToolEnabled, allowInternalWithoutSecret(environment),
                acceptServiceToken, inboundServiceToken, yuInboundToken, liInboundToken,
                serviceTokenActorEnabled, liEmrReadEnabled,
                hmacEnabled, hmacWindowSeconds, java.time.Clock.systemUTC(), objectMapper);
    }

    /**
     * 未配置内部密钥时仅两种本地组合允许内部端点无密钥头通过（下游仍校验 JWT/scope）：
     * test profile；或 local/dev profile + 演示登录开启 + local-stub 本地演示。
     * 其余（默认/公网 profile、joint、非演示）一律 fail-closed 401。
     */
    static boolean allowInternalWithoutSecret(Environment environment) {
        Set<String> profiles = Arrays.stream(environment.getActiveProfiles())
                .map(profile -> profile.trim().toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
        if (profiles.contains("test")) {
            return true;
        }
        boolean localProfile = profiles.contains("local") || profiles.contains("dev");
        boolean demoAuth = Boolean.parseBoolean(
                environment.getProperty("carelink.security.demo-auth-enabled", "false").trim());
        boolean localStub = "local-stub".equalsIgnoreCase(
                environment.getProperty("carelink.integration.mode", "").trim());
        return localProfile && demoAuth && localStub;
    }

    /**
     * 演示 mock 端点（写/重置演示数据）鉴权：ADMIN 角色 JWT 或内部服务密钥头二选一。
     * 未鉴权由入口点返回 401，已鉴权但非 ADMIN 且无有效密钥头返回 403。
     */
    static AuthorizationDecision demoMockAccess(
            Supplier<Authentication> authentication,
            RequestAuthorizationContext context,
            String serviceSecret
    ) {
        Authentication auth = authentication.get();
        boolean admin = auth != null && auth.isAuthenticated() && auth.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
        if (admin) {
            return new AuthorizationDecision(true);
        }
        String expected = serviceSecret == null ? "" : serviceSecret.trim();
        String provided = context.getRequest().getHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET);
        boolean secretOk = !expected.isEmpty() && provided != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.trim().getBytes(StandardCharsets.UTF_8));
        return new AuthorizationDecision(secretOk);
    }

    @Bean
    public FilterRegistrationBean<InternalServiceGuardFilter> internalServiceGuardFilterRegistration(
            InternalServiceGuardFilter filter
    ) {
        FilterRegistrationBean<InternalServiceGuardFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * CORS 白名单：默认仅本机源；统一前端跨源部署时经 CARELINK_CORS_ALLOWED_ORIGINS
     * 显式配置其域名（逗号分隔的 Origin 模式）。放行 Authorization 与幂等/追踪头。
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${carelink.security.cors-allowed-origins:}") String allowedOrigins
    ) {
        List<String> origins = Arrays.stream((allowedOrigins == null ? "" : allowedOrigins).split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList();
        if (origins.isEmpty()) {
            origins = List.of("http://localhost:*", "http://127.0.0.1:*");
        }
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOriginPatterns(origins);
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of(
                "Authorization", "Content-Type", "Idempotency-Key", "X-Request-Id", "X-User-Workstation"));
        configuration.setExposedHeaders(List.of("X-Request-Id"));
        configuration.setAllowCredentials(false);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        source.registerCorsConfiguration("/open/**", configuration);
        // 同主机前端经 nginx 反代时 Host 头丢端口（前端 8080、后端 8082），
        // Spring 判为跨源且白名单无公网源会 403 Invalid CORS request。
        // Origin 主机名与 Host/X-Forwarded-Host 相同视为同站部署，不走 CORS 校验；
        // 真跨站仍按白名单。
        return request -> isSameHostOrigin(request) ? null : source.getCorsConfiguration(request);
    }

    static boolean isSameHostOrigin(jakarta.servlet.http.HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return false;
        }
        String originHost;
        try {
            originHost = java.net.URI.create(origin.trim()).getHost();
        } catch (IllegalArgumentException ex) {
            return false;
        }
        if (originHost == null) {
            return false;
        }
        for (String header : List.of("X-Forwarded-Host", "Host")) {
            String value = request.getHeader(header);
            if (value == null || value.isBlank()) {
                continue;
            }
            String host = value.split(",")[0].trim();
            int colon = host.lastIndexOf(':');
            if (colon > 0 && host.indexOf(']') < colon) {
                host = host.substring(0, colon);
            }
            if (originHost.equalsIgnoreCase(host)) {
                return true;
            }
        }
        return false;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper,
            InpatientAuthenticationFilter inpatientAuthenticationFilter,
            InternalServiceGuardFilter internalServiceGuardFilter,
            WorkstationIsolationFilter workstationIsolationFilter,
            RateLimitFilter rateLimitFilter,
            CorsConfigurationSource corsConfigurationSource,
            @Value("${carelink.security.demo-auth-enabled:false}") boolean demoAuthEnabled,
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret
            , @Value("${carelink.metrics-token:}") String metricsToken
    ) throws Exception {
        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(internalServiceGuardFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(inpatientAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                // 限流在认证之后：actor 维度可读身份；未登录请求仍受 IP 维度约束。
                .addFilterAfter(rateLimitFilter, InpatientAuthenticationFilter.class)
                .addFilterAfter(workstationIsolationFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> {
                    // Swagger/api-docs 默认关闭（carelink.swagger.enabled=false 时无处理器，返回 404）；
                    // 仅显式开启开关时才暴露，故此处放行不构成默认暴露。
                    auth.requestMatchers(
                            "/api/inpatient/v1/health",
                            "/actuator/health",
                            "/v3/api-docs/**",
                            "/swagger-ui/**",
                            "/swagger-ui.html"
                    ).permitAll();
                    // 登录模式探活与真实登录代理免鉴权（登录本身由余组 AUTH-02
                    // 校验账号密码，非 joint/未开桥接时控制器内 403 拒绝）。
                    auth.requestMatchers(HttpMethod.GET, "/api/inpatient/v1/auth/mode")
                            .permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/inpatient/v1/auth/login")
                            .permitAll();
                    // 统一登录跳转接收免鉴权（code 换码/桥接验签在控制器内完成，
                    // 非 joint/未开桥接时控制器内 403 拒绝）。
                    auth.requestMatchers(HttpMethod.POST, "/api/inpatient/v1/auth/callback")
                            .permitAll();
                    // metrics/prometheus/info 不公开：ADMIN / 内部密钥 / 抓取令牌三选一。
                    auth.requestMatchers("/actuator/**")
                            .access((authentication, context) ->
                                    actuatorAccess(authentication, context, serviceSecret, metricsToken));
                    if (demoAuthEnabled) {
                        // 仅演示登录签发端点免鉴权；mock 写/重置端点须 ADMIN 或内部密钥头。
                        auth.requestMatchers("/api/inpatient/v1/demo-auth/token").permitAll();
                        auth.requestMatchers("/api/inpatient/v1/demo-auth/mock/**")
                                .access((authentication, context) ->
                                        demoMockAccess(authentication, context, serviceSecret));
                    }
                    // SSE 异步派发时 JWT 过滤器不再执行，初始请求已完成认证
                    auth.requestMatchers(request ->
                                    request.getDispatcherType() == jakarta.servlet.DispatcherType.ASYNC
                                            && "/api/inpatient/v1/ai/assistant/chat/stream"
                                                    .equals(request.getRequestURI()))
                            .permitAll();
                    auth.anyRequest().authenticated();
                })
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, resp, e) ->
                                SecurityErrorResponseWriter.write(
                                        resp, objectMapper, ErrorCode.UNAUTHORIZED, null,
                                        TraceContext.currentTraceId()))
                        .accessDeniedHandler((req, resp, e) ->
                                SecurityErrorResponseWriter.write(
                                        resp, objectMapper, ErrorCode.FORBIDDEN, null,
                                        TraceContext.currentTraceId()))
                );
        return http.build();
    }
}
