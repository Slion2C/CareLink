package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.SecurityProperties;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.carelink.inpatient.infrastructure.security.YuUserProfileResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 余组登录账号实时资料桥接（joint 模式）：
 * 调余组 GET /api/v1/auth/me 获取账号与实时角色，校验 ENABLED 与 token subject，
 * 为医护补齐科室/病区范围，并按 token 的 SHA-256 hex 做短期内存缓存（不存明文 JWT，不写日志）。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointYuUserProfileResolver implements YuUserProfileResolver {

    private static final int MAX_CACHE_ENTRIES = 1000;

    private final CommonInternalFeignClient common;
    private final StaffPort staffPort;
    private final WardRepository wardRepository;
    private final Clock clock;
    private final long cacheTtlSeconds;
    private final ConcurrentHashMap<String, CachedProfile> cache = new ConcurrentHashMap<>();

    @Autowired
    public JointYuUserProfileResolver(
            CommonInternalFeignClient common,
            StaffPort staffPort,
            WardRepository wardRepository,
            Clock clock,
            SecurityProperties securityProperties
    ) {
        this(common, staffPort, wardRepository, clock,
                securityProperties == null ? 30L : securityProperties.getYuJwtCacheTtlSeconds());
    }

    public JointYuUserProfileResolver(
            CommonInternalFeignClient common,
            StaffPort staffPort,
            WardRepository wardRepository,
            Clock clock,
            long cacheTtlSeconds
    ) {
        this.common = common;
        this.staffPort = staffPort;
        this.wardRepository = wardRepository;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.cacheTtlSeconds = cacheTtlSeconds;
    }

    @Override
    public AuthenticatedActor resolve(
            String rawAuthorization,
            String expectedUserId,
            Instant tokenExpiresAt,
            WorkstationMode requestedWorkstation
    ) {
        String authorization = requireBearer(rawAuthorization);
        Instant now = clock.instant();
        String cacheKey = sha256Hex(authorization);
        CachedProfile cached = cache.get(cacheKey);
        if (cached != null && now.isBefore(cached.cacheUntil())) {
            if (!matchesExpectedUser(expectedUserId, cached.userId())) {
                throw unauthorized();
            }
            return cached.toActor(requestedWorkstation);
        }
        if (cached != null) {
            cache.remove(cacheKey, cached);
        }

        RemoteEnvelope<CommonInternalFeignClient.YuAuthAccount> envelope;
        try {
            envelope = common.getAuthMe(authorization);
        } catch (RuntimeException ex) {
            throw unauthorized();
        }
        if (envelope == null || envelope.code() != 200 || envelope.data() == null) {
            throw unauthorized();
        }
        CommonInternalFeignClient.YuAuthAccount account = envelope.data();
        String userId = text(account.userId());
        if (userId == null || !matchesExpectedUser(expectedUserId, userId)) {
            throw unauthorized();
        }
        String status = text(account.status());
        if (status == null || !"ENABLED".equalsIgnoreCase(status)) {
            throw unauthorized();
        }
        Set<RoleCode> roles = mapRoles(account.roles());
        if (roles.isEmpty()) {
            throw unauthorized();
        }
        String displayName = text(account.realName());
        if (displayName == null) {
            displayName = text(account.username());
        }
        String departmentId = resolveDepartmentId(userId, roles);
        Set<String> wardIds = resolveWardIds(departmentId);

        Instant cacheUntil = cacheUntil(now, tokenExpiresAt);
        CachedProfile profile = new CachedProfile(
                userId, displayName, roles, wardIds, departmentId, cacheUntil);
        if (cacheTtlSeconds > 0 && now.isBefore(cacheUntil)) {
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                cache.clear();
            }
            cache.put(cacheKey, profile);
        }
        return profile.toActor(requestedWorkstation);
    }

    private String resolveDepartmentId(String userId, Set<RoleCode> roles) {
        boolean doctorLike = roles.stream().anyMatch(role ->
                role == RoleCode.DOCTOR || role == RoleCode.RESIDENT || role == RoleCode.ATTENDING
                        || role == RoleCode.CHIEF || role == RoleCode.EXAM_DOCTOR
                        || role == RoleCode.PHARMACIST);
        String departmentId = null;
        if (doctorLike && staffPort != null) {
            try {
                StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(userId);
                if (identity != null) {
                    departmentId = text(identity.departmentId());
                    if (departmentId == null) {
                        // 余组真实 COM-08（DoctorUserMapping）仅返回 doctorId + status，
                        // 回查 COM-07 getDoctor(doctorId, null) 取主科室（primary=true 优先，回退首个科室）。
                        departmentId = lookupDoctorDepartmentId(text(identity.doctorId()));
                    }
                }
            } catch (RuntimeException ignored) {
                // 医护目录暂不可用不阻断登录，科室/病区范围降级为空。
            }
        }
        boolean nurseLike = roles.contains(RoleCode.NURSE) || roles.contains(RoleCode.HEAD_NURSE);
        if (departmentId == null && nurseLike && staffPort != null) {
            try {
                StaffPort.NurseIdentity identity = staffPort.getNurseByUser(userId);
                if (identity != null) {
                    departmentId = text(identity.departmentId());
                }
            } catch (RuntimeException ignored) {
                // 护士目录失败同样优雅降级。
            }
        }
        return departmentId;
    }

    private String lookupDoctorDepartmentId(String doctorId) {
        if (doctorId == null || doctorId.isBlank() || staffPort == null) {
            return null;
        }
        try {
            StaffPort.DoctorBrief brief = staffPort.getDoctor(doctorId, null);
            if (brief == null || brief.departments() == null || brief.departments().isEmpty()) {
                return null;
            }
            String fallback = null;
            for (StaffPort.DoctorDepartment department : brief.departments()) {
                if (department == null) {
                    continue;
                }
                String departmentId = text(department.departmentId());
                if (departmentId == null) {
                    continue;
                }
                if (department.primary()) {
                    return departmentId;
                }
                if (fallback == null) {
                    fallback = departmentId;
                }
            }
            return fallback;
        } catch (RuntimeException ex) {
            // COM-07 回查失败优雅降级为无科室/无病区，不阻断登录。
            return null;
        }
    }

    private Set<String> resolveWardIds(String departmentId) {
        if (wardRepository == null || departmentId == null) {
            return Set.of();
        }
        long parsedDepartmentId;
        try {
            parsedDepartmentId = Long.parseLong(departmentId);
        } catch (NumberFormatException ex) {
            return Set.of();
        }
        if (parsedDepartmentId <= 0) {
            return Set.of();
        }
        try {
            List<WardEntity> wards = wardRepository.selectList(null);
            if (wards == null || wards.isEmpty()) {
                return Set.of();
            }
            Set<String> wardIds = new LinkedHashSet<>();
            for (WardEntity ward : wards) {
                if (ward == null || ward.getId() == null
                        || !Long.valueOf(parsedDepartmentId).equals(ward.getDepartmentId())) {
                    continue;
                }
                String status = text(ward.getStatus());
                if (status != null && !"ACTIVE".equalsIgnoreCase(status)
                        && !"ENABLED".equalsIgnoreCase(status)) {
                    continue;
                }
                wardIds.add(String.valueOf(ward.getId()));
            }
            return wardIds.isEmpty() ? Set.of() : Set.copyOf(wardIds);
        } catch (RuntimeException ex) {
            return Set.of();
        }
    }

    private Instant cacheUntil(Instant now, Instant tokenExpiresAt) {
        Instant ttlLimit = now.plusSeconds(Math.max(0L, cacheTtlSeconds));
        if (tokenExpiresAt == null) {
            return ttlLimit;
        }
        return tokenExpiresAt.isBefore(ttlLimit) ? tokenExpiresAt : ttlLimit;
    }

    private static boolean matchesExpectedUser(String expectedUserId, String actualUserId) {
        if (expectedUserId == null || expectedUserId.isBlank()) {
            return true;
        }
        return expectedUserId.trim().equals(actualUserId);
    }

    private static Set<RoleCode> mapRoles(List<String> rawRoles) {
        if (rawRoles == null || rawRoles.isEmpty()) {
            return Set.of();
        }
        Set<RoleCode> mapped = new LinkedHashSet<>();
        for (String raw : rawRoles) {
            String role = text(raw);
            if (role == null) {
                continue;
            }
            try {
                mapped.add(RoleCode.valueOf(role.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // 余组扩展角色码忽略，仅接受沈组已知角色。
            }
        }
        return mapped.isEmpty() ? Set.of() : Set.copyOf(mapped);
    }

    private static String requireBearer(String rawAuthorization) {
        if (rawAuthorization == null) {
            throw unauthorized();
        }
        String trimmed = rawAuthorization.trim();
        if (!trimmed.regionMatches(true, 0, "Bearer ", 0, 7)
                || trimmed.substring(7).trim().isEmpty()) {
            throw unauthorized();
        }
        return trimmed;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static String text(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static InpatientException unauthorized() {
        return new InpatientException(ErrorCode.UNAUTHORIZED, "未登录或 Token 过期");
    }

    private record CachedProfile(
            String userId,
            String username,
            Set<RoleCode> roles,
            Set<String> wardIds,
            String departmentId,
            Instant cacheUntil
    ) {
        AuthenticatedActor toActor(WorkstationMode requestedWorkstation) {
            return new AuthenticatedActor(
                    userId,
                    username,
                    roles,
                    wardIds,
                    departmentId,
                    YuUserProfileResolver.AUTH_SOURCE_YU_JWT,
                    Set.of(),
                    requestedWorkstation
            );
        }
    }
}
