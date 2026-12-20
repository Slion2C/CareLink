package com.carelink.inpatient.infrastructure.security;

import java.util.Set;

/**
 * 当前请求的住院域身份。wardIds 限制临床角色的数据范围；ADMIN 与 QC_OFFICER 可读全部病区。
 */
public record AuthenticatedActor(
        String userId,
        String username,
        Set<RoleCode> roles,
        Set<String> wardIds,
        String departmentId,
        String authSource
) {
    public AuthenticatedActor {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        wardIds = wardIds == null ? Set.of() : Set.copyOf(wardIds);
    }

    public boolean hasRole(RoleCode role) {
        return role != null && roles.contains(role);
    }

    public boolean canAccessWard(String wardId) {
        if (wardId == null || wardId.isBlank()) {
            return false;
        }
        if (hasRole(RoleCode.ADMIN) || hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        return wardIds.contains(wardId);
    }

    public boolean canSignEmr() {
        return roles.stream().anyMatch(RoleCode::canSignEmr);
    }

    public boolean canApproveOverflowTemporaryBed() {
        return roles.stream().anyMatch(RoleCode::canApproveOverflowTemporaryBed);
    }

    public boolean canVerifyOrder() {
        return roles.stream().anyMatch(RoleCode::canVerifyOrder);
    }
}
