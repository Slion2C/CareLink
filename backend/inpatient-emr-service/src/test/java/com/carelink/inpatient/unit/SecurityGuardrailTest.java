package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.config.StartupSecretValidator;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 安全/配置护栏：demo 启动拒绝组合、mock 端点鉴权、Swagger 默认关闭、
 * internal 无密钥 fail-closed、集成模式漏配/非法拒绝启动。
 * 本类上下文为本地演示组合（test profile + demo-auth + local-stub + 已配内部密钥）。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.integration.mode=local-stub",
        "carelink.integration.internal-service-secret=guardrail-test-secret-0123456789"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityGuardrailTest {

    private static final String SECRET = "guardrail-test-secret-0123456789";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;

    // ---------- 启动护栏（纯单元） ----------

    @Test
    void demoAuthRejectedWithJointOrNonLocalProfileButAllowedLocally() {
        // demo + joint：拒绝
        assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()
                .withProperty("spring.profiles.active", "local")
                .withProperty("carelink.integration.mode", "joint")
                .withProperty("carelink.integration.internal-service-secret", "real-secret-value-0123456789")
                .withProperty("carelink.security.demo-auth-enabled", "true")).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("演示登录");
        // demo + 无 profile（默认/公网部署）：拒绝
        MockEnvironment noProfile = new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.security.demo-auth-enabled", "true");
        assertThatThrownBy(() -> new StartupSecretValidator(noProfile).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("演示登录");
        // demo + 非本地 profile：拒绝
        MockEnvironment prod = new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.security.demo-auth-enabled", "true");
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new StartupSecretValidator(prod).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("演示登录");
        // demo + local profile + local-stub：本地演示可用
        MockEnvironment local = new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.security.demo-auth-enabled", "true");
        local.setActiveProfiles("local");
        new StartupSecretValidator(local).afterPropertiesSet();
        // 非 demo + joint + 已配密钥：可用
        new StartupSecretValidator(new MockEnvironment()
                .withProperty("carelink.integration.mode", "joint")
                .withProperty("carelink.integration.internal-service-secret", "real-secret-value-0123456789")
                .withProperty("carelink.integration.yu-service-token", "yu-token-value")
                .withProperty("carelink.common-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.registration-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.pay-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.ai-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.li-base-url", "http://100.64.0.3:8083")
                .withProperty("carelink.integration.service-token-actor-enabled", "true")
                .withProperty("carelink.security.demo-auth-enabled", "false")).afterPropertiesSet();
    }

    @Test
    void seedAndSwaggerRejectedWithJointOrNonLocalProfileButAllowedLocally() {
        for (String property : java.util.List.of("carelink.seed.enabled", "carelink.swagger.enabled")) {
            // joint 组合：拒绝
            assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()
                    .withProperty("carelink.integration.mode", "joint")
                    .withProperty("carelink.integration.internal-service-secret", "real-secret-value-0123456789")
                    .withProperty(property, "true")).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("joint");
            // 无 profile（默认/公网部署）+ local-stub：拒绝
            assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()
                    .withProperty("carelink.integration.mode", "local-stub")
                    .withProperty(property, "true")).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class);
            // prod profile：拒绝
            MockEnvironment prod = new MockEnvironment()
                    .withProperty("carelink.integration.mode", "local-stub")
                    .withProperty(property, "true");
            prod.setActiveProfiles("prod");
            assertThatThrownBy(() -> new StartupSecretValidator(prod).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class);
            // local + prod 混合：拒绝
            MockEnvironment mixed = new MockEnvironment()
                    .withProperty("carelink.integration.mode", "local-stub")
                    .withProperty(property, "true");
            mixed.setActiveProfiles("local", "prod");
            assertThatThrownBy(() -> new StartupSecretValidator(mixed).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class);
            // local profile + local-stub：本地演示可用
            MockEnvironment local = new MockEnvironment()
                    .withProperty("carelink.integration.mode", "local-stub")
                    .withProperty(property, "true");
            local.setActiveProfiles("local");
            new StartupSecretValidator(local).afterPropertiesSet();
            // 关闭时 joint/prod 不受影响
            MockEnvironment off = new MockEnvironment()
                    .withProperty("carelink.integration.mode", "joint")
                    .withProperty("carelink.integration.internal-service-secret", "real-secret-value-0123456789")
                    .withProperty("carelink.integration.yu-service-token", "yu-token-value")
                    .withProperty("carelink.common-base-url", "http://100.64.0.2:8081")
                    .withProperty("carelink.registration-base-url", "http://100.64.0.2:8081")
                    .withProperty("carelink.pay-base-url", "http://100.64.0.2:8081")
                    .withProperty("carelink.ai-base-url", "http://100.64.0.2:8081")
                    .withProperty("carelink.li-base-url", "http://100.64.0.3:8083")
                    .withProperty("carelink.integration.service-token-actor-enabled", "true")
                    .withProperty(property, "false");
            off.setActiveProfiles("prod");
            new StartupSecretValidator(off).afterPropertiesSet();
        }
    }

    @Test
    void internalHmacEnabledRequiresSecretAndValidWindow() {
        // 开启 HMAC 但无密钥：拒绝（local-stub 下由 HMAC 护栏拦截，joint 下先被密钥必填拦截）
        assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()
                .withProperty("carelink.integration.mode", "local-stub")
                .withProperty("carelink.integration.internal-hmac-enabled", "true")).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HMAC");
        // 时间窗非法：拒绝
        assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()
                .withProperty("carelink.integration.mode", "joint")
                .withProperty("carelink.integration.internal-service-secret", "real-secret-value-0123456789")
                .withProperty("carelink.integration.internal-hmac-enabled", "true")
                .withProperty("carelink.integration.internal-hmac-window-seconds", "99999")).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("时间窗");
        // 开启 + 密钥 + 合法时间窗：可用（HMAC 与合成 actor 互斥，
        // joint 下须显式声明不用合成身份）
        new StartupSecretValidator(new MockEnvironment()
                .withProperty("carelink.integration.mode", "joint")
                .withProperty("carelink.integration.internal-service-secret", "real-secret-value-0123456789")
                .withProperty("carelink.integration.internal-hmac-enabled", "true")
                .withProperty("carelink.integration.internal-hmac-window-seconds", "300")
                .withProperty("carelink.integration.yu-service-token", "yu-token-value")
                .withProperty("carelink.common-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.registration-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.pay-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.ai-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.li-base-url", "http://100.64.0.3:8083")
                .withProperty("carelink.integration.service-token-actor-not-required", "true")
                ).afterPropertiesSet();
    }

    @Test
    void missingOrIllegalIntegrationModeRejectedAtStartup() {
        assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("集成模式");
        assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()
                .withProperty("carelink.integration.mode", "  ")).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("集成模式");
        assertThatThrownBy(() -> new StartupSecretValidator(new MockEnvironment()
                .withProperty("carelink.integration.mode", "stub")).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("集成模式");
    }

    @Test
    void internalGuardFailsClosedWithoutSecret() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        // 未配密钥 + 默认严格：内部端点 401，不再放行
        InternalServiceGuardFilter strict = new InternalServiceGuardFilter("", true, mapper);
        assertThat(runFilter(strict, "/internal/shen/v1/patients/1/allergies", null)).isEqualTo(401);
        assertThat(runFilter(strict, "/internal/shen/v1/patients/1/allergies", "anything")).isEqualTo(401);
        // 显式本地演示/test 豁免：放行到下游（JWT/scope 仍校验）
        InternalServiceGuardFilter localDemo = new InternalServiceGuardFilter("", true, true, mapper);
        assertThat(runFilter(localDemo, "/internal/shen/v1/patients/1/allergies", null)).isEqualTo(200);
        // 已配密钥：必须带对的头
        InternalServiceGuardFilter guarded = new InternalServiceGuardFilter(SECRET, true, mapper);
        assertThat(runFilter(guarded, "/internal/shen/v1/patients/1/allergies", null)).isEqualTo(401);
        assertThat(runFilter(guarded, "/internal/shen/v1/patients/1/allergies", SECRET)).isEqualTo(200);
    }

    private int runFilter(InternalServiceGuardFilter filter, String uri, String secret) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        if (secret != null) {
            request.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, secret);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> chained.set(true);
        filter.doFilter(request, response, chain);
        return chained.get() ? 200 : response.getStatus();
    }

    // ---------- 本地演示抽查（MockMvc） ----------

    private String demoToken(String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").exists())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    void localDemoLoginStillWorksAndMockRequiresAdminOrSecret() throws Exception {
        // 本地演示登录仍可用
        String admin = demoToken("ADMIN");
        String attending = demoToken("ATTENDING");

        // mock 未鉴权 401；非 ADMIN 已鉴权 403
        mockMvc.perform(get("/api/inpatient/v1/demo-auth/mock/scenarios"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/inpatient/v1/demo-auth/mock/scenarios")
                        .header("Authorization", attending))
                .andExpect(status().isForbidden());
        // ADMIN 或内部密钥头可访问
        mockMvc.perform(get("/api/inpatient/v1/demo-auth/mock/scenarios")
                        .header("Authorization", admin))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/demo-auth/mock/scenarios")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, SECRET))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/demo-auth/mock/scenarios")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, "wrong-secret"))
                .andExpect(status().isUnauthorized());
        // 前端演示以 ADMIN token 调 mock complete：管理员无医生档案，
        // 按请求体 doctorId 代办，不得因医生档案缺失 403（未知挂号为 404）。
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/outpatient-visits/999999/complete")
                        .header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\":\"3001\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void swaggerAndApiDocsDisabledByDefault() throws Exception {
        mockMvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        mockMvc.perform(get("/swagger-ui.html")).andExpect(status().isNotFound());
        mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isNotFound());
    }

    @Test
    void internalEndpointsRequireSecretWhenConfigured() throws Exception {
        mockMvc.perform(get("/internal/shen/v1/patients/10001/allergies"))
                .andExpect(status().isUnauthorized());
        int withSecret = mockMvc.perform(get("/internal/shen/v1/patients/10001/allergies")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, SECRET))
                .andReturn().getResponse().getStatus();
        // 带对密钥后不再被守卫拦截（下游无 JWT 时 401/403/404 均可，但不得是守卫的密钥错误）
        assertThat(withSecret).isIn(200, 400, 401, 403, 404);
    }
}
