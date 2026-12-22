package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.interfaces.rest.DemoMockSandboxController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DemoMockSandboxSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void mockSandboxRoutesAreNotAccessibleWhenDemoAuthIsDisabled() throws Exception {
        int status = mockMvc.perform(get("/api/inpatient/v1/demo-auth/mock/scenarios"))
                .andReturn()
                .getResponse()
                .getStatus();
        assertThat(status).isIn(401, 403, 404);
    }

    @Test
    void serviceActorContextIsRestoredEvenWhenCallbackThrows() {
        AuthenticatedActor originalActor = new AuthenticatedActor(
                "2001", "resident", Set.of(RoleCode.RESIDENT), Set.of("W01"), "1001", "JWT");
        Authentication original = new ActorAuthenticationToken(originalActor);
        SecurityContextHolder.getContext().setAuthentication(original);

        assertThatThrownBy(() -> DemoMockSandboxController.withServiceActor(
                Set.of("shen.exam:write"),
                () -> {
                    AuthenticatedActor current = (AuthenticatedActor) SecurityContextHolder
                            .getContext().getAuthentication().getPrincipal();
                    assertThat(current.hasScope("shen.exam:write")).isTrue();
                    assertThat(current.userId()).isEqualTo("90003");
                    throw new IllegalStateException("模拟回调异常");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("模拟回调异常");

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(original);

        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> DemoMockSandboxController.withServiceActor(
                Set.of("shen.rx:write"),
                () -> {
                    throw new IllegalStateException("无原上下文回调异常");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}
