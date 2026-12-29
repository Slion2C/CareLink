package com.carelink.inpatient.infrastructure.security;

import java.time.Instant;

/**
 * 余组登录用户资料桥接：将余组用户 JWT 还原为沈组可用的实时角色、科室与病区范围。
 */
public interface YuUserProfileResolver {

    String AUTH_SOURCE_YU_JWT = "YU_JWT";

    AuthenticatedActor resolve(
            String rawAuthorization,
            String expectedUserId,
            Instant tokenExpiresAt,
            WorkstationMode requestedWorkstation
    );

    /** 退出时清除短期缓存，使注销后复核立即失败。 */
    default void evict(String rawAuthorization) {
    }
}
