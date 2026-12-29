package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.config.SecurityConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfigurationSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 同主机反代（前端 8080、后端 8082、Host 丢端口）不得被 CORS 403。 */
class CorsSameHostTest {

    private final CorsConfigurationSource source =
            new SecurityConfig().corsConfigurationSource("http://localhost:*,http://127.0.0.1:*");

    @Test
    void sameHostOriginSkipsCors() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/inpatient/v1/auth/callback");
        request.addHeader("Origin", "http://39.107.38.237:8080");
        request.addHeader("Host", "39.107.38.237");
        assertThat(source.getCorsConfiguration(request)).isNull();
    }

    @Test
    void crossSiteOriginStillChecked() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/inpatient/v1/auth/callback");
        request.addHeader("Origin", "http://evil.example.com");
        request.addHeader("Host", "39.107.38.237");
        assertThat(source.getCorsConfiguration(request)).isNotNull();
        assertThat(source.getCorsConfiguration(request).checkOrigin("http://evil.example.com")).isNull();
    }
}
