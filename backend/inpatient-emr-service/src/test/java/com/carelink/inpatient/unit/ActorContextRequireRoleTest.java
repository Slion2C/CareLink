package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ActorContextRequireRoleTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void emptyRoleListIsRejectedAndMatchingRolePasses() {
        AuthenticatedActor nurse = new AuthenticatedActor(
                "30001", "nurse_w1", Set.of(RoleCode.NURSE), Set.of("W01"), "D01", "JWT"
        );
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(nurse));

        assertThatThrownBy(() -> ActorContext.requireRole())
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> ActorContext.requireRole(new RoleCode[0]))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThat(ActorContext.requireRole(RoleCode.NURSE, RoleCode.HEAD_NURSE).userId()).isEqualTo("30001");
        assertThatThrownBy(() -> ActorContext.requireRole(RoleCode.CHIEF))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }
}
