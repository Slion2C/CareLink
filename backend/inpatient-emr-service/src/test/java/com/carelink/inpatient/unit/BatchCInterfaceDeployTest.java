package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.config.StartupSecretValidator;
import com.carelink.inpatient.infrastructure.idempotency.DbIdempotencyStore;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyRecord;
import com.carelink.inpatient.infrastructure.integration.joint.JointFeignRetryer;
import com.carelink.inpatient.infrastructure.persistence.entity.IdempotencyRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.IdempotencyRecordMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Request;
import feign.RetryableException;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 批次 C：内部面守卫、CORS/部署 fail-closed、Feign 重试、幂等落库、护士病区范围。 */
class BatchCInterfaceDeployTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void internalToolSwitchDefaultsOffAndSecretIsEnforcedWhenConfigured() throws Exception {
        InternalServiceGuardFilter off = new InternalServiceGuardFilter("", false, objectMapper);
        MockHttpServletResponse denied = run(off, "/internal/inpatient/v1/ai/tools", null);
        assertThat(denied.getStatus()).isEqualTo(403);

        InternalServiceGuardFilter guarded = new InternalServiceGuardFilter("s3cret-value", true, objectMapper);
        assertThat(run(guarded, "/internal/shen/v1/patients/1/allergies", null).getStatus()).isEqualTo(401);
        assertThat(run(guarded, "/internal/shen/v1/patients/1/allergies", "wrong").getStatus()).isEqualTo(401);
        assertThat(run(guarded, "/internal/shen/v1/patients/1/allergies", "s3cret-value").getStatus()).isEqualTo(200);
        // 非内部路径不受守卫影响
        assertThat(run(guarded, "/api/inpatient/v1/encounters", null).getStatus()).isEqualTo(200);
    }

    private MockHttpServletResponse run(InternalServiceGuardFilter filter, String uri, String secret) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        if (secret != null) {
            request.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, secret);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> chained.set(true);
        filter.doFilter(request, response, chain);
        if (chained.get()) {
            response.setStatus(200);
        }
        return response;
    }

    @Test
    void startupRejectsPlaceholderSecretsAndJointWithoutInternalSecret() {
        MockEnvironment placeholder = new MockEnvironment()
                .withProperty("carelink.security.jwt-secret", "local-demo-change-me-jwt-secret-0123456789");
        assertThatThrownBy(() -> new StartupSecretValidator(placeholder).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("占位密钥");

        MockEnvironment jointNoSecret = new MockEnvironment()
                .withProperty("carelink.integration.mode", "joint");
        assertThatThrownBy(() -> new StartupSecretValidator(jointNoSecret).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("内部服务密钥");

        MockEnvironment jointOk = new MockEnvironment()
                .withProperty("carelink.integration.mode", "joint")
                .withProperty("carelink.integration.internal-service-secret", "real-random-secret-value-0123456789")
                .withProperty("carelink.integration.yu-service-token", "yu-token-value")
                .withProperty("carelink.common-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.registration-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.pay-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.ai-base-url", "http://100.64.0.2:8081")
                .withProperty("carelink.li-base-url", "http://100.64.0.3:8083")
                .withProperty("carelink.integration.service-token-actor-enabled", "true");
        new StartupSecretValidator(jointOk).afterPropertiesSet();
    }

    @Test
    void feignRetryOnlyForIdempotentRequests() {
        JointFeignRetryer retryer = new JointFeignRetryer(3, 0);
        Request get = Request.create(Request.HttpMethod.GET, "http://x/internal/v1/a",
                Map.of(), null, StandardCharsets.UTF_8, null);
        retryer.continueOrPropagate(new RetryableException(503, "down", Request.HttpMethod.GET, (Throwable) null, (Long) null, get));
        retryer.continueOrPropagate(new RetryableException(503, "down", Request.HttpMethod.GET, (Throwable) null, (Long) null, get));
        assertThatThrownBy(() -> retryer.continueOrPropagate(
                new RetryableException(503, "down", Request.HttpMethod.GET, (Throwable) null, (Long) null, get)))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        Request postNoKey = Request.create(Request.HttpMethod.POST, "http://x/internal/v1/a",
                Map.of(), "{}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8, null);
        assertThatThrownBy(() -> new JointFeignRetryer(3, 0).continueOrPropagate(
                new RetryableException(503, "down", Request.HttpMethod.POST, (Throwable) null, (Long) null, postNoKey)))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        Request postWithKey = Request.create(Request.HttpMethod.POST, "http://x/internal/v1/a",
                Map.of("Idempotency-Key", List.of("k1")), "{}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8, null);
        new JointFeignRetryer(3, 0).continueOrPropagate(
                new RetryableException(503, "down", Request.HttpMethod.POST, (Throwable) null, (Long) null, postWithKey));
    }

    @Test
    void dbIdempotencyStoreSurvivesRestartAndExpires() {
        AtomicReference<IdempotencyRecordEntity> stored = new AtomicReference<>();
        IdempotencyRecordMapper mapper = (IdempotencyRecordMapper) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IdempotencyRecordMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "insert" -> {
                        stored.set((IdempotencyRecordEntity) args[0]);
                        yield 1;
                    }
                    case "selectOne" -> stored.get();
                    case "delete", "deleteById" -> {
                        stored.set(null);
                        yield 1;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        Instant now = Instant.parse("2026-12-26T00:00:00Z");
        Clock clock = Clock.fixed(now, java.time.ZoneOffset.UTC);
        DbIdempotencyStore first = new DbIdempotencyStore(mapper, objectMapper, clock);
        first.save(new IdempotencyRecord("u1", "D-01:1", "k1", "hash1", "result-1", now, now.plus(Duration.ofHours(24))));
        assertThat(stored.get()).isNotNull();
        assertThat(stored.get().getResultJson()).contains("result-1");

        // 新实例（模拟重启，内存为空）仍能从 DB 重放
        DbIdempotencyStore restarted = new DbIdempotencyStore(mapper, objectMapper, clock);
        assertThat(restarted.find("u1", "D-01:1", "k1", now.plus(Duration.ofHours(1))))
                .get().extracting(IdempotencyRecord::result).isEqualTo("result-1");
        // 24h 后过期
        assertThat(restarted.find("u1", "D-01:1", "k1", now.plus(Duration.ofHours(25)))).isEmpty();
    }

    @Test
    void nurseWardScopeFailClosedWhenWardIdsEmpty() {
        AuthenticatedActor nurseW01 = new AuthenticatedActor(
                "90005", "nurse", Set.of(RoleCode.NURSE), Set.of("W01"), "1001", "JWT");
        ClinicalAccess.assertNurseWardScope(nurseW01, 11L, "W01", 1001L);
        assertThatThrownBy(() -> ClinicalAccess.assertNurseWardScope(nurseW01, 12L, "W02", 1002L))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        // wardIds 为空 fail-closed：不再视为不限范围，病区与科室皆不命中拒绝；
        // 科室命中（病区所属科室=登录科室）仍放行，与读范围口径一致。
        AuthenticatedActor nurseNoScope = new AuthenticatedActor(
                "90005", "nurse", Set.of(RoleCode.NURSE), Set.of(), "1001", "JWT");
        assertThatThrownBy(() -> ClinicalAccess.assertNurseWardScope(nurseNoScope, 12L, "W02", 1002L))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        ClinicalAccess.assertNurseWardScope(nurseNoScope, 11L, "W01", 1001L);
        // 目标病区未知时同样只认科室命中
        assertThatThrownBy(() -> ClinicalAccess.assertNurseWardScope(nurseNoScope, null, null, 1002L))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        ClinicalAccess.assertNurseWardScope(nurseNoScope, null, null, 1001L);

        AuthenticatedActor chief = new AuthenticatedActor(
                "90004", "chief", Set.of(RoleCode.DOCTOR, RoleCode.CHIEF), Set.of("W01"), "1001", "JWT");
        ClinicalAccess.assertNurseWardScope(chief, 12L, "W02", 1002L);
    }
}
