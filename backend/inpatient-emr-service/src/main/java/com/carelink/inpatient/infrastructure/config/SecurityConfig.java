package com.carelink.inpatient.infrastructure.config;

import com.carelink.inpatient.domain.exception.ErrorCode;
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
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper,
            InpatientAuthenticationFilter inpatientAuthenticationFilter,
            WorkstationIsolationFilter workstationIsolationFilter,
            @Value("${carelink.security.demo-auth-enabled:false}") boolean demoAuthEnabled
    ) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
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
