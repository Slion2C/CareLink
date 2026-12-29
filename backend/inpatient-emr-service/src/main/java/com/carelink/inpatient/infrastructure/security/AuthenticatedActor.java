package com.carelink.inpatient.infrastructure.security;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 当前请求的住院域身份。wardIds 限制临床角色的数据范围；ADMIN 与 QC_OFFICER 可读全部病区。
 * scopes 用于 /open/inpatient/v1 对外共享接口的精确服务授权，与角色正交。
 */
public record AuthenticatedActor(
        String userId,
        String username,
        Set<RoleCode> roles,
        Set<String> wardIds,
        String departmentId,
        String authSource,
        Set<String> scopes,
        WorkstationMode workstation
) {
    public AuthenticatedActor {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        wardIds = wardIds == null ? Set.of() : Set.copyOf(wardIds);
        scopes = normalizeScopes(scopes);
    }

    /**
     * 兼容旧调用方与既有测试的 7 参构造，未携带工作站维度。
     */
    public AuthenticatedActor(
            String userId,
            String username,
            Set<RoleCode> roles,
            Set<String> wardIds,
            String departmentId,
            String authSource,
            Set<String> scopes
    ) {
        this(userId, username, roles, wardIds, departmentId, authSource, scopes, null);
    }

    /**
     * 兼容旧调用方与既有测试的 6 参构造，未携带服务 scope 与工作站维度。
     */
    public AuthenticatedActor(
            String userId,
            String username,
            Set<RoleCode> roles,
            Set<String> wardIds,
            String departmentId,
            String authSource
    ) {
        this(userId, username, roles, wardIds, departmentId, authSource, Set.of(), null);
    }

    public boolean isOutpatientWorkstation() {
        return workstation == WorkstationMode.OUTPATIENT;
    }

    public boolean isInpatientWorkstation() {
        return workstation == WorkstationMode.INPATIENT;
    }

    public boolean hasRole(RoleCode role) {
        return role != null && roles.contains(role);
    }

    public boolean hasScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return false;
        }
        return scopes.contains(scope.trim());
    }

    public boolean isStaff() {
        return roles.stream().anyMatch(RoleCode::isStaff);
    }

    public boolean canAccessWard(String wardId) {
        if (isOutpatientWorkstation()) {
            return false;
        }
        if (!isStaff()) {
            return false;
        }
        if (wardId == null || wardId.isBlank()) {
            return false;
        }
        if (hasRole(RoleCode.ADMIN) || hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        return wardIds.contains(wardId);
    }

    /**
     * 护士长病区管理回落：HEAD_NURSE 且 wardIds 未下发（为空）时视为本地病区
     * 管理角色（联调科室编号未对齐）；wardIds 非空时尊重授权范围。目标病区是否
     * 本地 ACTIVE 由调用方确认。普通 NURSE 不走此回落。
     */
    public boolean isHeadNurseWardManager() {
        return isStaff() && !isOutpatientWorkstation()
                && hasRole(RoleCode.HEAD_NURSE)
                && (wardIds == null || wardIds.isEmpty());
    }

    /**
     * 护士病区级读回落（用户 2026-12-29 定版）：普通 NURSE 与 HEAD_NURSE 在
     * wardIds 未下发（为空）时可只读本地 ACTIVE 病区级数据（床位/护理/危急值/
     * 交班/住院/病历/医嘱/费用/出院/过敏等读入口），不因责任护士未对齐整页 403；
     * wardIds 非空时尊重授权范围。仅读不写：分床/派工/校对/签收/结算等写入口
     * 仍走 isHeadNurseWardManager / 责任 / 指派判定，不随本回落放大。
     */
    public boolean isNurseWardReader() {
        return isStaff() && !isOutpatientWorkstation()
                && (hasRole(RoleCode.NURSE) || hasRole(RoleCode.HEAD_NURSE))
                && (wardIds == null || wardIds.isEmpty());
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

    private static Set<String> normalizeScopes(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String scope : raw) {
            if (scope == null) {
                continue;
            }
            String trimmed = scope.trim();
            if (!trimmed.isEmpty()) {
                normalized.add(trimmed);
            }
        }
        return Set.copyOf(normalized);
    }
}
