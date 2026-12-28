package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 入站服务令牌全链：只带 X-Service-Token（无用户 JWT）调 /internal 接口，
 * 开关开启时按调用方凭据合成最小权限服务 actor（余组病历/过敏读+开放只读、
 * 李组检查/处方回调读写、旧共用令牌/共享密钥收窄只读），身份不信自报
 * serviceId；/api 仅白名单只读端点可达、配置类端点 403；错令牌 401；
 * 开关关闭时不合成、下游鉴权 401。
 * 下游链模拟 SecurityConfig anyRequest().authenticated() + 内部接口
 * requireStaff + scope 校验（与 AllergyService/InternalEmrShareService 一致）。
 */
class InboundServiceTokenActorTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private InternalServiceGuardFilter guard(boolean actorEnabled) {
        return new InternalServiceGuardFilter(
                "internal-secret", false, false, true, "inbound-token",
                "yu-inbound-token", "li-inbound-token",
                actorEnabled, false, 300, java.time.Clock.systemUTC(), mapper);
    }

    /** 返回下游状态码；actorOut 捕获下游看到的身份（无身份为 null）。 */
    private int runChain(InternalServiceGuardFilter guard, MockHttpServletRequest request,
                         AtomicReference<AuthenticatedActor> actorOut) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain downstream = (req, res) -> {
            AuthenticatedActor actor = ActorContext.currentActor().orElse(null);
            actorOut.set(actor);
            if (actor == null || !actor.isStaff()) {
                ((MockHttpServletResponse) res).setStatus(401);
                return;
            }
            String uri = request.getRequestURI();
            String requiredScope = uri.contains("/allergies") ? "shen.emr:read"
                    : uri.contains("exam-execution") ? "shen.exam:write"
                    : uri.contains("pharmacy-status") ? "shen.rx:write" : null;
            if (requiredScope != null && !actor.hasScope(requiredScope)) {
                ((MockHttpServletResponse) res).setStatus(403);
                return;
            }
            ((MockHttpServletResponse) res).setStatus(200);
        };
        guard.doFilter(request, response, downstream);
        return response.getStatus();
    }

    private MockHttpServletRequest internalRequest(String header, String value) {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/internal/shen/v1/patients/1/allergies");
        if (header != null) {
            request.addHeader(header, value);
        }
        return request;
    }

    @Test
    void yuTokenOnlyReachesInternalEndpointWithReadOnlyScopes() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        MockHttpServletRequest request = internalRequest("X-Service-Token", "yu-inbound-token");
        // 自报 serviceId 伪造为李组也不得改变身份：只认凭据
        request.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_ID, "li-pharmacy-service");
        int status = runChain(guard(true), request, actor);

        assertThat(status).isEqualTo(200);
        assertThat(actor.get()).isNotNull();
        assertThat(actor.get().userId()).isEqualTo("service:yu");
        assertThat(actor.get().authSource())
                .isEqualTo(InternalServiceGuardFilter.AUTH_SOURCE_SERVICE_TOKEN);
        // 最小权限：非 ADMIN、无签字/核对权、无病区范围
        assertThat(actor.get().roles()).containsExactly(RoleCode.EXAM_DOCTOR);
        assertThat(actor.get().hasRole(RoleCode.ADMIN)).isFalse();
        assertThat(actor.get().canSignEmr()).isFalse();
        assertThat(actor.get().canVerifyOrder()).isFalse();
        assertThat(actor.get().canAccessWard("1")).isFalse();
        // 余组仅病历/过敏读 + 开放只读，无检查/处方读写
        assertThat(actor.get().scopes()).isEqualTo(InternalServiceGuardFilter.YU_ACTOR_SCOPES);
        assertThat(actor.get().scopes()).doesNotContain(
                "shen.exam:read", "shen.exam:write", "shen.rx:read", "shen.rx:write");
    }

    @Test
    void liTokenHasExamRxCallbackScopesButNoEmrRead() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        MockHttpServletRequest exam = new MockHttpServletRequest(
                "POST", "/internal/shen/v1/inpatient-order-plans/1/exam-execution");
        exam.addHeader("X-Service-Token", "li-inbound-token");
        exam.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_ID, "yu-common-service");
        assertThat(runChain(guard(true), exam, actor)).isEqualTo(200);
        assertThat(actor.get().userId()).isEqualTo("service:li");
        assertThat(actor.get().scopes()).isEqualTo(InternalServiceGuardFilter.LI_ACTOR_SCOPES);

        SecurityContextHolder.clearContext();
        actor.set(null);
        MockHttpServletRequest pharmacy = new MockHttpServletRequest(
                "POST", "/internal/shen/v1/prescriptions/RX1/pharmacy-status");
        pharmacy.addHeader("X-Service-Token", "li-inbound-token");
        assertThat(runChain(guard(true), pharmacy, actor)).isEqualTo(200);

        // 李组令牌无病历/过敏读：下游 scope 校验 403
        SecurityContextHolder.clearContext();
        actor.set(null);
        assertThat(runChain(guard(true),
                internalRequest("X-Service-Token", "li-inbound-token"), actor)).isEqualTo(403);
        assertThat(actor.get().hasScope("shen.emr:read")).isFalse();

        // 余组令牌无检查写：下游 scope 校验 403
        SecurityContextHolder.clearContext();
        actor.set(null);
        MockHttpServletRequest yuExam = new MockHttpServletRequest(
                "POST", "/internal/shen/v1/inpatient-order-plans/1/exam-execution");
        yuExam.addHeader("X-Service-Token", "yu-inbound-token");
        assertThat(runChain(guard(true), yuExam, actor)).isEqualTo(403);
    }

    @Test
    void legacyTokenScopesNarrowedToReadOnly() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        assertThat(runChain(guard(true),
                internalRequest("X-Service-Token", "inbound-token"), actor)).isEqualTo(200);
        assertThat(actor.get().userId()).isEqualTo("service:legacy");
        assertThat(actor.get().scopes())
                .isEqualTo(InternalServiceGuardFilter.LEGACY_ACTOR_SCOPES)
                .doesNotContain("shen.exam:write", "shen.rx:write");

        // 旧共用令牌写回调被下游 scope 校验拒绝，须改用李组独立令牌
        SecurityContextHolder.clearContext();
        actor.set(null);
        MockHttpServletRequest exam = new MockHttpServletRequest(
                "POST", "/internal/shen/v1/inpatient-order-plans/1/exam-execution");
        exam.addHeader("X-Service-Token", "inbound-token");
        assertThat(runChain(guard(true), exam, actor)).isEqualTo(403);
    }

    @Test
    void secretHeaderAlsoSynthesizesActor() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        int status = runChain(guard(true),
                internalRequest(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, "internal-secret"),
                actor);
        assertThat(status).isEqualTo(200);
        // 共享密钥不区分调用方：独立身份且 scope 收窄只读
        assertThat(actor.get().userId()).isEqualTo("service:internal-secret");
        assertThat(actor.get().scopes())
                .isEqualTo(InternalServiceGuardFilter.LEGACY_ACTOR_SCOPES)
                .doesNotContain("shen.exam:write", "shen.rx:write");
    }

    @Test
    void wrongTokenIs401AndNoActor() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        int status = runChain(guard(true),
                internalRequest("X-Service-Token", "wrong-token"), actor);
        assertThat(status).isEqualTo(401);
        assertThat(actor.get()).isNull();
        assertThat(ActorContext.currentActor()).isEmpty();
    }

    @Test
    void actorSwitchOffKeepsTokenOnlyRequestUnauthorized() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        int status = runChain(guard(false),
                internalRequest("X-Service-Token", "yu-inbound-token"), actor);
        // 守卫放行令牌，但不合成身份，下游鉴权 401（既有行为，开关默认关）
        assertThat(status).isEqualTo(401);
        assertThat(actor.get()).isNull();
    }

    @Test
    void existingJwtActorIsNotOverwritten() throws Exception {
        AuthenticatedActor jwtActor = new AuthenticatedActor(
                "42", "doctor", Set.of(RoleCode.ATTENDING), Set.of("1"), null, "JWT",
                Set.of("shen.emr:read"));
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(jwtActor));
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        int status = runChain(guard(true),
                internalRequest("X-Service-Token", "yu-inbound-token"), actor);
        assertThat(status).isEqualTo(200);
        assertThat(actor.get().userId()).isEqualTo("42");
    }

    @Test
    void apiWhitelistAndOpenReadOnlyReachableButWritesAreNot() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        MockHttpServletRequest get = new MockHttpServletRequest(
                "GET", "/open/inpatient/v1/wards/1/bed-availability");
        get.addHeader("X-Service-Token", "yu-inbound-token");
        assertThat(runChain(guard(true), get, actor)).isEqualTo(200);
        assertThat(actor.get().hasScope("inpatient.bed:read")).isTrue();

        // /api 白名单只读端点：余组凭据可达
        SecurityContextHolder.clearContext();
        actor.set(null);
        MockHttpServletRequest whitelist = new MockHttpServletRequest(
                "GET", "/api/inpatient/v1/bed-availability");
        whitelist.addHeader("X-Service-Token", "yu-inbound-token");
        assertThat(runChain(guard(true), whitelist, actor)).isEqualTo(200);
        assertThat(actor.get().userId()).isEqualTo("service:yu");

        SecurityContextHolder.clearContext();
        actor.set(null);
        MockHttpServletRequest post = new MockHttpServletRequest(
                "POST", "/api/inpatient/v1/encounters");
        post.addHeader("X-Service-Token", "yu-inbound-token");
        // 写操作不合成身份：无用户 JWT 时下游 401
        assertThat(runChain(guard(true), post, actor)).isEqualTo(401);
        assertThat(actor.get()).isNull();
    }

    @Test
    void apiNonWhitelistAndConfigEndpointsRejectSyntheticActor() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        // 配置类 staff 端点：有效服务凭据亦 403，不合成 actor
        for (String uri : java.util.List.of(
                "/api/inpatient/v1/config/room-types",
                "/api/inpatient/v1/config/wards/1/floor-layouts",
                "/api/inpatient/v1/encounters",
                "/api/inpatient/v1/wards")) {
            SecurityContextHolder.clearContext();
            actor.set(null);
            MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
            request.addHeader("X-Service-Token", "yu-inbound-token");
            assertThat(runChain(guard(true), request, actor)).as(uri).isEqualTo(403);
            assertThat(actor.get()).as(uri).isNull();
        }
        // 李组凭据无开放只读/床位 scope：/open 与白名单 bed-availability 均 403
        for (String uri : java.util.List.of(
                "/open/inpatient/v1/wards/1/bed-availability",
                "/api/inpatient/v1/bed-availability")) {
            SecurityContextHolder.clearContext();
            actor.set(null);
            MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
            request.addHeader("X-Service-Token", "li-inbound-token");
            assertThat(runChain(guard(true), request, actor)).as(uri).isEqualTo(403);
            assertThat(actor.get()).as(uri).isNull();
        }
    }

    @Test
    void apiWrongTokenIs401AndNoCredentialPassesThrough() throws Exception {
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        MockHttpServletRequest wrong = new MockHttpServletRequest(
                "GET", "/api/inpatient/v1/encounters");
        wrong.addHeader("X-Service-Token", "wrong-token");
        assertThat(runChain(guard(true), wrong, actor)).isEqualTo(401);

        // 不带服务凭据的普通请求不受守卫影响（走 JWT，下游无身份时 401）
        MockHttpServletRequest plain = new MockHttpServletRequest(
                "GET", "/api/inpatient/v1/encounters");
        assertThat(runChain(guard(true), plain, actor)).isEqualTo(401);
        assertThat(actor.get()).isNull();

        // 开关关闭时 /api 带令牌也不合成
        MockHttpServletRequest get = new MockHttpServletRequest(
                "GET", "/api/inpatient/v1/bed-availability");
        get.addHeader("X-Service-Token", "yu-inbound-token");
        assertThat(runChain(guard(false), get, actor)).isEqualTo(401);
        assertThat(actor.get()).isNull();
    }
}
