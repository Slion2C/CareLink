package com.carelink.inpatient.application.nursing;

import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Set;

final class NursingRules {

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final Set<String> SHIFTS = Set.of("DAY", "EVENING", "NIGHT");
    static final Set<String> TASK_STATUSES = Set.of(
            "PENDING", "ASSIGNED", "IN_PROGRESS", "COMPLETED", "PARTIAL",
            "PATIENT_REFUSED", "DELAYED", "SKIPPED", "CANCELLED");
    static final Set<String> ASSIGNABLE = Set.of("PENDING", "ASSIGNED", "DELAYED");
    static final Set<String> STARTABLE = Set.of("PENDING", "ASSIGNED", "DELAYED");
    static final Set<String> SUBMITTABLE = Set.of("PENDING", "ASSIGNED", "IN_PROGRESS", "DELAYED");
    static final Set<String> COMPLETE_STATUSES = Set.of("COMPLETED", "PARTIAL", "PATIENT_REFUSED", "DELAYED");
    static final Set<String> TERMINAL_PLANS = Set.of("EXECUTED", "SKIPPED", "CANCELLED");
    /** Phase 5：仅未提交费用可作废退费，已提交/已结算不自动退（ChargeVoidPolicy）。 */
    static final Set<String> REFUNDABLE = Set.of("UNBILLED");

    private NursingRules() {
    }

    static long parseId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    static long nurseKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士编号无效");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士编号无效");
        }
    }

    static Long optionalNurseFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseId(raw, "护士编号");
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            return null;
        }
        try {
            return Long.valueOf(actor.userId().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String oneOf(String value, Set<String> allowed, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        String text = value.trim();
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
    }

    static String optionalOneOf(String value, Set<String> allowed, String label) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return oneOf(value, allowed, label);
    }

    static void requireVersion(Long version) {
        if (version == null || version < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
    }

    static void requireMatch(Integer current, Long expected) {
        requireVersion(expected);
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, expected)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE);
        }
    }

    static void assertStatus(ExecutionTaskEntity task, Set<String> allowed, String message) {
        if (task.getStatus() == null || !allowed.contains(task.getStatus())) {
            throw new DomainExceptions.StateConflictException(message);
        }
    }

    static int page(int page) {
        if (page < 1) {
            throw new DomainExceptions.ValidationException("page 必须从 1 开始");
        }
        return page;
    }

    static int size(int size) {
        if (size < 1 || size > 100) {
            throw new DomainExceptions.ValidationException("size 必须在 1 到 100 之间");
        }
        return size;
    }

    static LocalDate today(Clock clock) {
        return LocalDate.ofInstant(clock.instant(), SHANGHAI);
    }

    static LocalDate dateOrToday(String raw, Clock clock) {
        if (raw == null || raw.isBlank()) {
            return today(clock);
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new DomainExceptions.ValidationException("日期格式必须为 YYYY-MM-DD");
        }
    }

    static LocalDate businessDate(LocalDateTime plannedAtUtc) {
        if (plannedAtUtc == null) {
            throw new DomainExceptions.StateConflictException("护理任务缺少计划时间");
        }
        return plannedAtUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(SHANGHAI).toLocalDate();
    }

    static LocalDateTime windowStart(LocalDate day) {
        return LocalDateTime.ofInstant(day.atStartOfDay(SHANGHAI).toInstant(), ZoneOffset.UTC);
    }

    static LocalDateTime windowEnd(LocalDate day) {
        return windowStart(day.plusDays(1));
    }

    static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static boolean on(Integer value) {
        return value != null && value != 0;
    }
}
