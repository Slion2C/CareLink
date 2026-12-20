package com.carelink.inpatient.infrastructure.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * 放进 SecurityContext 的住院身份。角色使用 ROLE_ 前缀，便于方法级鉴权。
 */
public class ActorAuthenticationToken extends AbstractAuthenticationToken {

    private final AuthenticatedActor actor;

    public ActorAuthenticationToken(AuthenticatedActor actor) {
        super(actor.roles().stream().map(role -> new SimpleGrantedAuthority("ROLE_" + role.name())).toList());
        this.actor = actor;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public Object getPrincipal() {
        return actor;
    }

    public AuthenticatedActor actor() {
        return actor;
    }
}
