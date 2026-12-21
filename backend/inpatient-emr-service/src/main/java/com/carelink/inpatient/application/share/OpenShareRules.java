package com.carelink.inpatient.application.share;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Set;

/**
 * 模块 J 对外只读共享的 scope、病区范围与日期班次规则。
 */
public final class OpenShareRules {

    public static final String SCOPE_INPATIENT_READ = "inpatient:read";
    public static final String SCOPE_BED_READ = "inpatient.bed:read";
    public static final String SCOPE_ORDER_READ = "inpatient.order:read";
    public static final String SCOPE_EMR_READ = "inpatient.emr:read";
    public static final String SCOPE_WORKLOAD_READ = "inpatient.workload:read";

    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    public static final Set<String> SHIFTS = Set.of("DAY", "EVENING", "NIGHT");

    private OpenShareRules() {
    }

    public static void assertScope(AuthenticatedActor actor, String scope) {
        if (actor == null || !actor.hasScope(scope)) {
            throw new DomainExceptions.AccessDeniedForResourceException("缺少开放接口 scope: " + scope);
        }
    }

    /**
     * 复用 AuthenticatedActor.canAccessWard 语义：ADMIN/QC_OFFICER 可读全部，其余角色按病区 ID 或编码授权。
     */
    public static void assertWardAccess(AuthenticatedActor actor, WardEntity ward) {
        if (actor == null || ward == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
        }
        String wardId = text(ward.getId());
        if (!actor.canAccessWard(wardId) && !actor.canAccessWard(ward.getWardCode())) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区");
        }
    }

    public static long parseId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    public static Long optionalId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseId(raw, label);
    }

    public static String optional(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    public static String optionalOneOf(String raw, Set<String> allowed, String label) {
        String value = optional(raw);
        if (value == null) {
            return null;
        }
        if (!allowed.contains(value)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return value;
    }

    public static LocalDate today(Clock clock) {
        return LocalDate.ofInstant(clock.instant(), SHANGHAI);
    }

    public static LocalDate dateOrToday(String raw, Clock clock) {
        String value = optional(raw);
        if (value == null) {
            return today(clock);
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("日期格式必须为 YYYY-MM-DD");
        }
    }

    public static String shiftOrCurrent(String raw, Clock clock) {
        String value = optional(raw);
        if (value != null) {
            if (!SHIFTS.contains(value)) {
                throw new DomainExceptions.ValidationException("班次不在允许范围内");
            }
            return value;
        }
        int hour = clock.instant().atZone(SHANGHAI).getHour();
        if (hour >= 8 && hour <= 15) {
            return "DAY";
        }
        if (hour >= 16) {
            return "EVENING";
        }
        return "NIGHT";
    }

    public static LocalDateTime windowStart(LocalDate day) {
        return LocalDateTime.ofInstant(day.atStartOfDay(SHANGHAI).toInstant(), ZoneOffset.UTC);
    }

    public static LocalDateTime windowEnd(LocalDate day) {
        return windowStart(day.plusDays(1));
    }

    public static LocalDateTime utcNow(Clock clock) {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    public static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    public static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    public static boolean on(Integer value) {
        return value != null && value != 0;
    }
}
