package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;

/**
 * 从 SecurityContext 读取当前操作者。未认证是 50002，越权是 50003。
 */
public final class ActorContext {

    private ActorContext() {
    }

    public static Optional<AuthenticatedActor> currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof ActorAuthenticationToken token && token.isAuthenticated()) {
            return Optional.of(token.actor());
        }
        return Optional.empty();
    }

    public static AuthenticatedActor requireActor() {
        return currentActor().orElseThrow(() -> new InpatientException(ErrorCode.UNAUTHORIZED, "未登录或登录已失效"));
    }

    /**
     * 仅工作人员（除 PATIENT 外的 7 个角色）可访问既有住院/配置/开放接口；PATIENT 返回 403。
     */
    public static AuthenticatedActor requireStaff() {
        AuthenticatedActor actor = requireActor();
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者角色不能访问工作人员接口");
        }
        return actor;
    }

    public static AuthenticatedActor requireRole(RoleCode... roles) {
        AuthenticatedActor actor = requireActor();
        if (roles == null || roles.length == 0) {
            throw new DomainExceptions.ValidationException("requireRole 必须指定角色");
        }
        for (RoleCode role : roles) {
            if (actor.hasRole(role)) {
                return actor;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException("当前角色不能执行该操作");
    }

    public static AuthenticatedActor requireCanSignEmr() {
        AuthenticatedActor actor = requireActor();
        if (!actor.canSignEmr()) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前角色没有病历签字权");
        }
        return actor;
    }

    public static AuthenticatedActor requireCanApproveOverflowTemporaryBed() {
        AuthenticatedActor actor = requireActor();
        if (!actor.canApproveOverflowTemporaryBed()) {
            throw new DomainExceptions.AccessDeniedForResourceException("只有主任医师可以审批超上限加床");
        }
        return actor;
    }

    public static AuthenticatedActor requireWardAccess(String wardId) {
        AuthenticatedActor actor = requireActor();
        if (!actor.canAccessWard(wardId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问病区 " + wardId);
        }
        return actor;
    }
}
