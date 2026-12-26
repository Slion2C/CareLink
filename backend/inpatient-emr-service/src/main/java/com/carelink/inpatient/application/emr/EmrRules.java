package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Set;

final class EmrRules {

    static final String INPATIENT = "INPATIENT";
    static final String OUTPATIENT = "OUTPATIENT";
    static final String DRAFT = "DRAFT";
    static final String PENDING_SIGN = "PENDING_SIGN";
    static final String SIGNED = "SIGNED";
    static final String ARCHIVED = "ARCHIVED";
    static final String VOID = "VOID";
    static final String RESIDENT_DRAFT = "RESIDENT_DRAFT";
    static final String ATTENDING_REVIEW = "ATTENDING_REVIEW";
    static final String RETURNED_QC = "RETURNED_QC";
    static final String MANUAL = "MANUAL";
    static final String MANUAL_EDIT = "MANUAL_EDIT";
    static final String AMENDMENT = "AMENDMENT";
    static final String ON_TIME = "ON_TIME";
    static final String BLOCKING = "BLOCKING";
    static final String WARNING = "WARNING";
    static final String OVERDUE = "OVERDUE";
    /** D-18 临期预警窗口与前端 useQualityControl.QC_DUE_WARNING_HOURS 对齐。 */
    static final Duration QC_WARNING_WINDOW = Duration.ofHours(6);
    static final String ALLERGY_SOURCE = "患者过敏档案(SH-EMR-01)";

    static final Set<String> INPATIENT_TYPES = Set.of(
            "ADMISSION", "FIRST_COURSE", "WARD_ROUND", "DAILY_COURSE", "RESCUE", "DISCHARGE", "SUMMARY");
    static final Set<String> OUTPATIENT_TYPES = Set.of(
            "OUTPATIENT_INITIAL", "OUTPATIENT_FOLLOWUP", "EMERGENCY_NOTE");
    static final Set<String> CREATION_SOURCES = Set.of("AI_ASSISTED", "MANUAL", "COPIED");
    static final Set<String> OPEN_ENCOUNTER = Set.of("PRE_ADMISSION", "IN_HOSPITAL", "PENDING_DISCHARGE");
    static final Set<String> RECORD_STATUSES = Set.of(DRAFT, PENDING_SIGN, SIGNED, ARCHIVED, VOID);

    private EmrRules() {
    }

    record Due(String rule, LocalDateTime at) {
    }

    static Due dueFor(String recordType, Instant now) {
        Duration duration = switch (recordType) {
            case "ADMISSION" -> Duration.ofHours(24);
            case "FIRST_COURSE" -> Duration.ofHours(8);
            case "RESCUE" -> Duration.ofHours(6);
            case "WARD_ROUND", "DAILY_COURSE", "DISCHARGE", "SUMMARY" -> Duration.ofHours(24);
            default -> null;
        };
        if (duration == null) {
            return new Due(null, null);
        }
        String rule = switch (recordType) {
            case "ADMISSION" -> "入院记录24小时内完成";
            case "FIRST_COURSE" -> "首次病程8小时内完成";
            case "RESCUE" -> "抢救记录6小时内完成";
            default -> "文书24小时内完成";
        };
        LocalDateTime at = LocalDateTime.ofInstant(now.plus(duration), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        return new Due(rule, at);
    }

    /**
     * D-18 qc_status 按 dueAt 刷新：已归档/作废不计时效；无截止时间保持 ON_TIME；
     * 已过截止 OVERDUE，剩余 ≤6 小时 WARNING，其余 ON_TIME。已签名但未归档仍按时效展示，
     * 与前端 qcDueState 口径一致（终态 ARCHIVED/VOID 才消除）。
     */
    static String qcStatus(String status, LocalDateTime dueAt, LocalDateTime now) {
        if (ARCHIVED.equals(status) || VOID.equals(status) || dueAt == null || now == null) {
            return ON_TIME;
        }
        if (now.isAfter(dueAt)) {
            return OVERDUE;
        }
        if (!dueAt.isAfter(now.plus(QC_WARNING_WINDOW))) {
            return WARNING;
        }
        return ON_TIME;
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

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    static String limit(String value, int max, String label, boolean required) {
        if (value == null || value.isBlank()) {
            if (required) {
                throw new DomainExceptions.ValidationException(label + "不能为空");
            }
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw new DomainExceptions.ValidationException(label + "长度不能超过" + max);
        }
        return trimmed;
    }

    static void requireVersion(Integer current, Long expected) {
        if (expected == null) {
            throw new DomainExceptions.ValidationException("version 不能为空");
        }
        Long actual = current == null ? null : current.longValue();
        if (!Objects.equals(actual, expected)) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(PersistenceFailures.VERSION_CONFLICT_MESSAGE);
        }
    }

    static long actorId(AuthenticatedActor actor) {
        return parseId(actor.userId(), "操作者编号");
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

    static String optionalToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    static boolean resolved(Integer flag) {
        return flag != null && flag == 1;
    }
}
