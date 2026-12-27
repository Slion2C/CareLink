package com.carelink.inpatient.application.common;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

/**
 * 病区存在性校验与数据范围访问守卫。
 */
public final class WardAccessGuard {

    private WardAccessGuard() {
    }

    public static WardEntity requireWard(WardRepository wardRepository, Long wardId) {
        if (wardRepository == null || wardId == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        WardEntity ward = wardRepository.selectById(wardId);
        if (ward == null) {
            throw new DomainExceptions.ResourceNotFoundException("病区不存在");
        }
        return ward;
    }

    public static boolean canAccessWard(AuthenticatedActor actor, WardEntity ward) {
        if (actor == null || ward == null) {
            return false;
        }
        String id = ward.getId() == null ? null : Long.toString(ward.getId());
        return actor.canAccessWard(id) || actor.canAccessWard(ward.getWardCode());
    }

    public static void assertWardAccess(AuthenticatedActor actor, WardEntity ward, String message) {
        if (!canAccessWard(actor, ward)) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
    }
}
