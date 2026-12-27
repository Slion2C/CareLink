package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.application.common.UtcTimes;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.springframework.dao.DuplicateKeyException;

import java.security.SecureRandom;
import java.time.Clock;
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
import java.util.function.IntSupplier;
import java.util.function.Supplier;

public final class AdmissionRules {

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final Set<String> SOURCE_TYPES = Set.of("OUTPATIENT", "EMERGENCY", "INTERNAL");
    static final Set<String> PRIORITIES = Set.of("NORMAL", "URGENT", "EMERGENCY");
    static final Set<String> SEVERITIES = Set.of("STABLE", "SERIOUS", "CRITICAL");
    static final Set<String> INSURANCE_TYPES = Set.of(
            "EMPLOYEE_MI", "RESIDENT_MI", "SELF_PAY", "COMMERCIAL", "CROSS_PROVINCE");
    static final Set<String> CANCELLABLE = Set.of("DRAFT", "SUBMITTED", "ACCEPTED", "WAIT_BED");
    static final Set<String> APPLICATION_STATUSES = Set.of(
            "DRAFT", "SUBMITTED", "ACCEPTED", "WAIT_BED", "ADMITTED", "DISCHARGED", "REJECTED", "CANCELLED");

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final int NUMBER_ATTEMPTS = 3;
    private static final char[] NODE_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray();

    enum DuplicateKind {
        NUMBER, ACTIVE_PATIENT, OTHER, NONE
    }

    private AdmissionRules() {
    }

    record InsuranceSnapshot(String insuranceType, boolean overridden) {
    }

    static InsuranceSnapshot insurance(String requested, String remote) {
        String original = blankToNull(remote);
        if (requested == null || requested.isBlank()) {
            return new InsuranceSnapshot(original, false);
        }
        String chosen = requested.trim();
        return new InsuranceSnapshot(chosen, !Objects.equals(chosen, original));
    }

    static String admissionType(String sourceType) {
        return switch (sourceType) {
            case "OUTPATIENT" -> "ELECTIVE";
            case "EMERGENCY" -> "EMERGENCY";
            case "INTERNAL" -> "TRANSFER";
            default -> throw new DomainExceptions.ValidationException("来源类型不在允许范围内");
        };
    }

    public static String nodeToken(SecureRandom random) {
        byte[] bytes = new byte[6];
        random.nextBytes(bytes);
        char[] token = new char[6];
        for (int i = 0; i < token.length; i++) {
            token[i] = NODE_ALPHABET[Byte.toUnsignedInt(bytes[i]) % NODE_ALPHABET.length];
        }
        return new String(token);
    }

    static String applyNo(Instant instant, String nodeToken, int sequence) {
        return numbered("ZYSQ", instant, nodeToken, sequence);
    }

    public static String inpatientNo(Instant instant, String nodeToken, int sequence) {
        return numbered("IP", instant, nodeToken, sequence);
    }

    /**
     * LIKE 转义符用 !。H2 的 MySQL 模式不把字符串里的 \\ 收成一个反斜杠，ESCAPE '\\' 会变成两个字符。
     * ! 在 H2 和 MySQL 8 里都是一个字符。反斜杠因此按字面匹配，不再充当转义符。
     */
    static String likePattern(String keyword) {
        String escaped = keyword.trim()
                .replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
        return "%" + escaped + "%";
    }

    /**
     * 单号唯一冲突最多重试 3 次。uk_encounter_application、uk_encounter_active_patient（重复收住院）以及无法识别的唯一冲突立即转 409，不重试。
     */
    public static void insertRetryingNumber(
            Runnable prepareAttempt,
            IntSupplier insert,
            Supplier<String> generatedNumber,
            String numberConflictMessage,
            String otherConflictMessage
    ) {
        DomainExceptions.StateConflictException lastNumberConflict = null;
        for (int attempt = 0; attempt < NUMBER_ATTEMPTS; attempt++) {
            prepareAttempt.run();
            try {
                if (insert.getAsInt() != 1) {
                    throw new IllegalStateException("插入没有写入一行");
                }
                return;
            } catch (RuntimeException ex) {
                DuplicateKind kind = classifyDuplicate(ex, generatedNumber.get());
                if (kind == DuplicateKind.NUMBER) {
                    lastNumberConflict = new DomainExceptions.StateConflictException(numberConflictMessage);
                    continue;
                }
                if (kind == DuplicateKind.ACTIVE_PATIENT) {
                    // V17 生成列唯一键 uk_encounter_active_patient：并发重复收住院的 DB 仲裁结果。
                    throw new DomainExceptions.StateConflictException(
                            "患者已在院，不能重复收住院");
                }
                if (kind == DuplicateKind.OTHER) {
                    throw new DomainExceptions.StateConflictException(otherConflictMessage);
                }
                throw ex;
            }
        }
        throw lastNumberConflict == null
                ? new DomainExceptions.StateConflictException(numberConflictMessage)
                : lastNumberConflict;
    }

    /**
     * 先认索引名。插入失败文本会列出全部列，不能靠 application_id 判断是不是申请唯一键。
     */
    static DuplicateKind classifyDuplicate(Throwable error, String generatedNumber) {
        StringBuilder messages = new StringBuilder();
        boolean duplicate = false;
        Throwable current = error;
        while (current != null) {
            if (current instanceof DuplicateKeyException) {
                duplicate = true;
            }
            String text = current.getMessage();
            if (text != null) {
                messages.append(text).append('\n');
                String lower = text.toLowerCase();
                if (lower.contains("duplicate") || lower.contains("unique index") || text.contains("23505")) {
                    duplicate = true;
                }
            }
            current = current.getCause();
        }
        if (!duplicate) {
            return DuplicateKind.NONE;
        }
        String blob = messages.toString().toLowerCase();
        if (blob.contains("uk_encounter_active_patient") || blob.contains("active_patient_id")) {
            return DuplicateKind.ACTIVE_PATIENT;
        }
        if (blob.contains("uk_encounter_application")) {
            return DuplicateKind.OTHER;
        }
        if (blob.contains("uk_application_no") || blob.contains("uk_encounter_inpatient_no")) {
            return DuplicateKind.NUMBER;
        }
        if (generatedNumber != null && !generatedNumber.isBlank() && blob.contains(generatedNumber.toLowerCase())) {
            return DuplicateKind.NUMBER;
        }
        return DuplicateKind.OTHER;
    }

    public static LocalDateTime utcNow(Clock clock) {
        return UtcTimes.now(clock);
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

    public static void requireVersion(Long version) {
        if (version == null || version < 0) {
            throw new DomainExceptions.ValidationException("version 必填且不能为负");
        }
    }

    public static void optionalVersion(Long version) {
        if (version != null && version < 0) {
            throw new DomainExceptions.ValidationException("version 不能为负");
        }
    }

    public static String reason(String raw) {
        String text = required(raw, "原因");
        if (text.length() > 500) {
            throw new DomainExceptions.ValidationException("原因不能超过 500 字");
        }
        return text;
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

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    static boolean on(Integer value) {
        return value != null && value != 0;
    }

    static int flag(Boolean value) {
        return Boolean.TRUE.equals(value) ? 1 : 0;
    }

    static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String numbered(String prefix, Instant instant, String nodeToken, int sequence) {
        if (instant == null || nodeToken == null || nodeToken.length() != 6) {
            throw new IllegalArgumentException("业务单号缺少统一的时间或节点标识");
        }
        String day = LocalDate.ofInstant(instant, SHANGHAI).format(DAY);
        String raw = prefix + day + nodeToken + String.format("%06d", Math.floorMod(sequence, 1_000_000));
        if (raw.length() > 32) {
            throw new IllegalStateException("业务单号超过 32 位");
        }
        return raw;
    }
}
