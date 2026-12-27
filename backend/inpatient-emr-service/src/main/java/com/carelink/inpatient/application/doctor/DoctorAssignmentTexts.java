package com.carelink.inpatient.application.doctor;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Set;

/** 医生分配的文本/编号/版本校验与时间格式化（主服务与协作者共用，口径唯一）。 */
final class DoctorAssignmentTexts {

    static final String TYPE_DOCTOR = "DOCTOR_ASSIGNMENT";

    private DoctorAssignmentTexts() {
    }

    static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        return value.trim();
    }

    static String optional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    static String oneOf(String value, Set<String> allowed, String label) {
        String text = required(value, label);
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
    }

    static long requiredId(String raw, String label) {
        String text = required(raw, label);
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    static Long optionalId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return requiredId(raw, label);
    }

    static void requireVersion(Long version) {
        if (version == null || version < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
    }

    static void requireExactVersion(Integer current, Long requested) {
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, requested)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("资源已被并发修改，请刷新后重试");
        }
    }

    static String limit(String value, int max, String label) {
        String text = optional(value);
        if (text != null && text.length() > max) {
            throw new DomainExceptions.ValidationException(label + "不能超过 " + max + " 字");
        }
        return text;
    }

    static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            return null;
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static Long requireActorId(AuthenticatedActor actor) {
        Long id = actorId(actor);
        if (id == null) {
            throw new DomainExceptions.ValidationException("当前账号不能作为分配人");
        }
        return id;
    }
}
