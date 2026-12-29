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

    /**
     * 病区级入口访问：授权病区命中，或护士长 wardIds 未下发时管理本地 ACTIVE 病区
     * （护理/交班/危急值/床位等入口专用；高级配置/对外共享仍走 canAccessWard，不放大）。
     */
    public static boolean canAccessLocalWard(AuthenticatedActor actor, WardEntity ward) {
        if (canAccessWard(actor, ward)) {
            return true;
        }
        return ward != null && actor != null && actor.isHeadNurseWardManager()
                && "ACTIVE".equals(ward.getStatus());
    }

    /**
     * 病区级读入口访问：授权病区命中，或护士（普通/护士长）wardIds 未下发时
     * 只读本地 ACTIVE 病区（护理列表/工作量、危急值队列、交班汇总等读入口）。
     * 写入口（派工/执行等）仍走 canAccessLocalWard，不随读放大。
     */
    public static boolean canReadLocalWard(AuthenticatedActor actor, WardEntity ward) {
        if (canAccessWard(actor, ward)) {
            return true;
        }
        return ward != null && actor != null && actor.isNurseWardReader()
                && "ACTIVE".equals(ward.getStatus());
    }

    public static void assertWardAccess(AuthenticatedActor actor, WardEntity ward, String message) {
        if (!canAccessWard(actor, ward)) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
    }
}
