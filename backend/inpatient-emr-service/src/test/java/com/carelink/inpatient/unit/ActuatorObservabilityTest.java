package com.carelink.inpatient.unit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 可观测端点鉴权：health 公开探活且无 Redis 时仍 UP（缓存降级不打 DOWN）；
 * metrics/prometheus 不公开，抓取令牌或内部密钥可访问；限流不误伤健康检查。
 * test profile 排除 Redis 自动配置，本类同时覆盖无 Redis 降级启动路径。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "carelink.metrics-token=test-metrics-token-0123456789",
        "carelink.integration.internal-service-secret=test-internal-secret-0123456789",
        // test profile 默认关闭限流（防同 IP 大量演示登录误报 429），本类显式开启测限流。
        "carelink.rate-limit.enabled=true",
        "carelink.rate-limit.ip-limit=3",
        "carelink.rate-limit.actor-limit=0"
})
class ActuatorObservabilityTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("health 公开且无 Redis 时仍 UP，不露组件明细")
    void healthIsPublicAndUpWithoutRedis() throws Exception {
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.components").doesNotExist());
        }
    }

    @Test
    @DisplayName("prometheus/metrics 未鉴权 401，抓取令牌或内部密钥可访问")
    void metricsEndpointsRequireAuth() throws Exception {
        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/prometheus").header("Authorization", "Bearer wrong-token"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/actuator/prometheus")
                        .header("Authorization", "Bearer test-metrics-token-0123456789"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("jvm_")));
        mockMvc.perform(get("/actuator/metrics")
                        .header("X-Internal-Service-Secret", "test-internal-secret-0123456789"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.names").isArray());
    }

    @Test
    @DisplayName("普通 API 超 IP 限流返回 429 中文提示，健康检查不受影响")
    void rateLimitReturns429ButHealthExempt() throws Exception {
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/inpatient/v1/wards"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(get("/api/inpatient/v1/wards"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429))
                .andExpect(jsonPath("$.message").value("请求过于频繁，请稍后再试"));
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/health"))
                .andExpect(status().isOk());
    }
}
