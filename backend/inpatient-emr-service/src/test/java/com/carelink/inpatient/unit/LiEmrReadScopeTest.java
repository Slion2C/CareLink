package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 李组病历只读开关（CARELINK_LI_EMR_READ_ENABLED，默认关）：开启时李组
 * 合成 actor 追加 shen.emr:read + inpatient.emr:read 只读 scope；
 * 关闭时与现状完全一致（无病历读）。余组 scope 不受开关影响。
 */
class LiEmrReadScopeTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private InternalServiceGuardFilter guard(boolean liEmrReadEnabled) {
        return new InternalServiceGuardFilter(
                "internal-secret", false, false, true, "inbound-token",
                "yu-inbound-token", "li-inbound-token",
                true, liEmrReadEnabled, false, 300, java.time.Clock.systemUTC(), mapper);
    }

    private AuthenticatedActor runInternal(InternalServiceGuardFilter guard, String token)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/internal/shen/v1/patients/1/allergies");
        request.addHeader("X-Service-Token", token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<AuthenticatedActor> actor = new AtomicReference<>();
        FilterChain downstream = (req, res) ->
                actor.set(ActorContext.currentActor().orElse(null));
        guard.doFilter(request, response, downstream);
        assertThat(response.getStatus()).isEqualTo(200);
        return actor.get();
    }

    @Test
    void liEmrReadEnabledAddsReadOnlyEmrScopes() throws Exception {
        AuthenticatedActor actor = runInternal(guard(true), "li-inbound-token");

        assertThat(actor).isNotNull();
        assertThat(actor.userId()).isEqualTo("service:li");
        assertThat(actor.scopes())
                .isEqualTo(InternalServiceGuardFilter.LI_ACTOR_SCOPES_WITH_EMR_READ);
        assertThat(actor.scopes()).contains(
                "shen.emr:read", "inpatient.emr:read",
                "shen.exam:write", "shen.rx:write");
        // 只追加只读：无病历写、无开放只读共享 scope
        assertThat(actor.scopes()).doesNotContain(
                "shen.emr:write", "inpatient.emr:write",
                "inpatient:read", "inpatient.bed:read",
                "inpatient.order:read", "inpatient.workload:read");
    }

    @Test
    void liEmrReadDisabledKeepsCurrentScopes() throws Exception {
        AuthenticatedActor actor = runInternal(guard(false), "li-inbound-token");

        assertThat(actor).isNotNull();
        assertThat(actor.scopes()).isEqualTo(InternalServiceGuardFilter.LI_ACTOR_SCOPES);
        assertThat(actor.scopes()).doesNotContain("shen.emr:read", "inpatient.emr:read");
    }

    @Test
    void yuScopesUnaffectedByLiEmrReadSwitch() throws Exception {
        AuthenticatedActor actor = runInternal(guard(true), "yu-inbound-token");

        assertThat(actor).isNotNull();
        assertThat(actor.userId()).isEqualTo("service:yu");
        assertThat(actor.scopes()).isEqualTo(InternalServiceGuardFilter.YU_ACTOR_SCOPES);
    }
}
