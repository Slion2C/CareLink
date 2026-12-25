package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Set;

final class OrderRules {

    static final ZoneId SHANGHAI = OrderFrequencyPlanner.SHANGHAI;
    static final String DRAFT = "DRAFT";
    static final String PENDING_VERIFY = "PENDING_VERIFY";
    static final String ACTIVE = "ACTIVE";
    static final String RETURNED = "RETURNED";
    static final String STOPPED = "STOPPED";
    static final String COMPLETED = "COMPLETED";
    static final String CANCELLED = "CANCELLED";
    static final String TASK_CREATED = "TASK_CREATED";
    static final String PENDING = "PENDING";
    static final String EXECUTED = "EXECUTED";
    static final String SKIPPED = "SKIPPED";
    static final String ASSIGNED = "ASSIGNED";
    static final String DELAYED = "DELAYED";
    static final String PARTIAL = "PARTIAL";
    static final String UNBILLED = "UNBILLED";
    static final String SUBMITTED = "SUBMITTED";
    static final String REFUND_PENDING = "REFUND_PENDING";
    static final String ORDER_ITEM = "ORDER_ITEM";
    static final String LONG = "LONG";
    static final String IN_HOSPITAL = "IN_HOSPITAL";
    static final String PRE_ADMISSION = "PRE_ADMISSION";

    static final Set<String> ORDER_TYPES = Set.of(LONG, "STAT", "PRN");
    static final Set<String> SOURCES = Set.of("MANUAL", "AI_SUGGESTED", "PATHWAY");
    static final Set<String> ITEM_TYPES = Set.of("DRUG", "LAB", "EXAM", "TREATMENT", "NURSING", "BED", "CONSULT");
    static final Set<String> ORDER_STATUSES = Set.of(
            DRAFT, PENDING_VERIFY, ACTIVE, RETURNED, STOPPED, COMPLETED, CANCELLED);
    static final Set<String> CANCELLABLE = Set.of(DRAFT, PENDING_VERIFY, RETURNED);
    static final Set<String> KEPT_PLAN_STATUSES = Set.of(EXECUTED, SKIPPED, CANCELLED);
    static final Set<String> OPEN_PLAN_STATUSES = Set.of(PENDING, TASK_CREATED);
    static final Set<String> CANCELLABLE_TASK_STATUSES = Set.of(PENDING, ASSIGNED, DELAYED);
    /** Phase 5：未提交费用作废退费；已提交/已结算不自动退（见 ChargeVoidPolicy）。 */
    static final Set<String> REFUNDABLE_CHARGE_STATUSES = Set.of(UNBILLED);
    static final String VOID = "VOID";
    /** 长期医嘱允许频次，与 OrderFrequencyPlanner.schedule 一一对应。 */
    static final Set<String> FREQUENCY_CODES = Set.of(
            "QD", "DAILY", "BID", "TID", "QOD", "Q4H", "Q6H", "Q8H", "Q12H", "QN");

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final BigDecimal QTY_ZERO = new BigDecimal("0.000");

    private OrderRules() {
    }

    static String orderNo(Instant instant, String nodeToken, int sequence) {
        if (instant == null || nodeToken == null || nodeToken.length() != 6) {
            throw new IllegalArgumentException("医嘱号缺少统一的时间或节点标识");
        }
        String raw = "ORD" + LocalDate.ofInstant(instant, SHANGHAI).format(DAY)
                + nodeToken + String.format("%06d", Math.floorMod(sequence, 1_000_000));
        if (raw.length() > 32) {
            throw new IllegalStateException("医嘱号超过 32 位");
        }
        return raw;
    }

    /**
     * 静脉、肌注途径生成注射任务，其余药品生成给药任务。契约只核对任务条数。
     */
    static String taskType(String itemType, String routeCode) {
        return switch (itemType) {
            case "DRUG" -> injection(routeCode) ? "INJECTION" : "MEDICATION";
            case "LAB" -> "LAB_COLLECT";
            case "EXAM" -> "EXAM_TRANSPORT";
            case "NURSING" -> "NURSING_CARE";
            default -> "MONITORING";
        };
    }

    static String shiftCode(LocalDateTime plannedUtc) {
        int hour = plannedUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(SHANGHAI).getHour();
        if (hour >= 8 && hour <= 15) {
            return "DAY";
        }
        if (hour >= 16) {
            return "EVENING";
        }
        return "NIGHT";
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

    static Long optionalId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseId(raw, label);
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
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

    static String oneOf(String value, Set<String> allowed, String label) {
        String text = required(value, label);
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
    }

    static String optionalOneOf(String value, Set<String> allowed, String label) {
        String text = optional(value);
        if (text == null) {
            return null;
        }
        if (!allowed.contains(text)) {
            throw new DomainExceptions.ValidationException(label + "不在允许范围内");
        }
        return text;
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

    static String limit(String value, int max, String label, boolean required) {
        String text = required ? required(value, label) : optional(value);
        if (text != null && text.length() > max) {
            throw new DomainExceptions.ValidationException(label + "不能超过 " + max + " 字");
        }
        return text;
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

    static void optionalMatch(Integer current, Long expected) {
        if (expected == null) {
            return;
        }
        requireMatch(current, expected);
    }

    static BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    static BigDecimal quantity(BigDecimal value) {
        if (value == null) {
            throw new DomainExceptions.ValidationException("数量不能为空");
        }
        if (value.compareTo(BigDecimal.ZERO) <= 0) {
            throw new DomainExceptions.ValidationException("数量必须大于 0");
        }
        BigDecimal scaled = value.setScale(3, RoundingMode.HALF_UP);
        if (scaled.compareTo(QTY_ZERO) <= 0) {
            throw new DomainExceptions.ValidationException("数量必须大于 0");
        }
        return scaled;
    }

    static BigDecimal unitPrice(BigDecimal value) {
        BigDecimal price = money(value);
        if (price.compareTo(BigDecimal.ZERO) < 0) {
            throw new DomainExceptions.ValidationException("单价不能为负");
        }
        return price;
    }

    static BigDecimal amount(BigDecimal quantity, BigDecimal unitPrice) {
        return money(quantity.multiply(unitPrice));
    }

    static int flag(Boolean value) {
        return Boolean.TRUE.equals(value) ? 1 : 0;
    }

    static boolean on(Integer value) {
        return value != null && value != 0;
    }

    static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static LocalDateTime utc(OffsetDateTime time) {
        if (time == null) {
            return null;
        }
        return LocalDateTime.ofInstant(time.toInstant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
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

    private static boolean injection(String routeCode) {
        String route = optional(routeCode);
        if (route == null) {
            return false;
        }
        String code = route.toUpperCase();
        return "IV".equals(code) || "IVGTT".equals(code) || "IM".equals(code)
                || "IVD".equals(code) || "IH".equals(code) || route.contains("注射");
    }
}
