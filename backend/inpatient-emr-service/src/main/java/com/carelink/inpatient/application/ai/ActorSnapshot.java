package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;

import java.util.Set;

public record ActorSnapshot(
        String userId,
        Set<RoleCode> roles,
        Set<String> wardIds,
        String departmentId,
        long doctorId,
        String traceId
) {
    public ActorSnapshot {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        wardIds = wardIds == null ? Set.of() : Set.copyOf(wardIds);
    }

    public static ActorSnapshot from(AuthenticatedActor actor, long doctorId, String traceId) {
        return new ActorSnapshot(actor.userId(), actor.roles(), actor.wardIds(), actor.departmentId(), doctorId, traceId);
    }

    public AuthenticatedActor actor() {
        return new AuthenticatedActor(userId, userId, roles, wardIds, departmentId, "ASYNC");
    }
}
