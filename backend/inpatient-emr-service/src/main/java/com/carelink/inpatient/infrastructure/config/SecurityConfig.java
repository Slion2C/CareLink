package com.carelink.inpatient.infrastructure.config;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.carelink.inpatient.infrastructure.security.InpatientAuthenticationFilter;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.carelink.inpatient.infrastructure.security.WorkstationIsolationFilter;
import com.carelink.inpatient.interfaces.rest.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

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
            ObjectMapper objectMapper
    ) {
        return new InpatientAuthenticationFilter(jwtTokenService, securityProperties, objectMapper);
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
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret,
            @Value("${carelink.integration.ai-tool-enabled:false}") boolean aiToolEnabled
    ) {
        return new InternalServiceGuardFilter(serviceSecret, aiToolEnabled, objectMapper);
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
                "Authorization", "Content-Type", "Idempotency-Key", "X-Request-Id"));
        configuration.setExposedHeaders(List.of("X-Request-Id"));
        configuration.setAllowCredentials(false);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        source.registerCorsConfiguration("/open/**", configuration);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper,
            InpatientAuthenticationFilter inpatientAuthenticationFilter,
            InternalServiceGuardFilter internalServiceGuardFilter,
            WorkstationIsolationFilter workstationIsolationFilter,
            CorsConfigurationSource corsConfigurationSource,
            @Value("${carelink.security.demo-auth-enabled:false}") boolean demoAuthEnabled
    ) throws Exception {
        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(internalServiceGuardFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(inpatientAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(workstationIsolationFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(
                            "/api/inpatient/v1/health",
                            "/actuator/health",
                            "/v3/api-docs/**",
                            "/swagger-ui/**"
                    ).permitAll();
                    if (demoAuthEnabled) {
                        auth.requestMatchers("/api/inpatient/v1/demo-auth/**").permitAll();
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
                        .authenticationEntryPoint((req, resp, e) -> {
                            resp.setStatus(ErrorCode.UNAUTHORIZED.getHttpStatus().value());
                            resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
                            resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            objectMapper.writeValue(
                                    resp.getWriter(),
                                    ApiResponse.error(ErrorCode.UNAUTHORIZED, null, TraceContext.currentTraceId())
                            );
                        })
                        .accessDeniedHandler((req, resp, e) -> {
                            resp.setStatus(ErrorCode.FORBIDDEN.getHttpStatus().value());
                            resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
                            resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            objectMapper.writeValue(
                                    resp.getWriter(),
                                    ApiResponse.error(ErrorCode.FORBIDDEN, null, TraceContext.currentTraceId())
                            );
                        })
                );
        return http.build();
    }
}
