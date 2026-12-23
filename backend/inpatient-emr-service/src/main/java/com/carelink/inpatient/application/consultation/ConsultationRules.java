package com.carelink.inpatient.application.consultation;

import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationSaveRequest;
import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationView;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import org.springframework.dao.DuplicateKeyException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Set;

public final class ConsultationRules {

    public static final String OUTPATIENT = "OUTPATIENT";
    public static final String INPATIENT = "INPATIENT";
    static final String SAVED = "SAVED";
    public static final String RECORD_GENERATED = "RECORD_GENERATED";
    public static final String RECORD_SIGNED = "RECORD_SIGNED";
    static final Set<String> ENDED_REGISTRATION = Set.of("CANCELLED", "COMPLETED", "NO_SHOW", "EXPIRED");
    static final Set<String> CLOSED_ENCOUNTER = Set.of("CANCELLED", "VOID");
    static final int NUMBER_ATTEMPTS = 3;

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private ConsultationRules() {
    }

    record Fields(
            String chiefComplaint,
            String presentIllness,
            String pastHistory,
            String physicalExam,
            String initialDiagnosis,
            String note,
            Long version
    ) {
    }

    static Fields fields(ConsultationSaveRequest command) {
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        String chief = required(command.chiefComplaint(), 1000, "主诉");
        VitalSignsRules.requirePlausible(command.physicalExam());
        return new Fields(
                chief,
                optional(command.presentIllness(), 2000, "现病史"),
                optional(command.pastHistory(), 2000, "既往史"),
                optional(command.physicalExam(), 2000, "体格检查"),
                optional(command.initialDiagnosis(), 1000, "初步诊断"),
                optional(command.note(), 2000, "问诊备注"),
                command.version()
        );
    }

    static void requireCreateVersion(Long version) {
        if (version != null && version != 0L) {
            throw versionConflict();
        }
    }

    static void requireUpdateVersion(Integer current, Long expected) {
        if (expected == null || current == null || expected.longValue() != current.longValue()) {
            throw versionConflict();
        }
    }

    static void assertEditable(String status) {
        if (RECORD_SIGNED.equals(status)) {
            throw new DomainExceptions.StateConflictException("问诊已签名，不能修改");
        }
    }

    static String consultationNo(Instant instant, String nodeToken, int sequence) {
        if (instant == null || nodeToken == null || nodeToken.length() != 6) {
            throw new IllegalArgumentException("问诊号缺少统一的时间或节点标识");
        }
        String raw = "WZ" + LocalDate.ofInstant(instant, SHANGHAI).format(DAY)
                + nodeToken
                + String.format("%06d", Math.floorMod(sequence, 1_000_000));
        if (raw.length() > 32) {
            throw new IllegalStateException("问诊号超过 32 位");
        }
        return raw;
    }

    static boolean numberConflict(Throwable error, String number) {
        if (!duplicate(error)) {
            return false;
        }
        String blob = messages(error).toLowerCase();
        if (blob.contains("uk_consultation_registration") || blob.contains("uk_consultation_encounter")) {
            return false;
        }
        if (blob.contains("uk_consultation_no")) {
            return true;
        }
        return number != null && !number.isBlank() && blob.contains(number.toLowerCase());
    }

    static boolean duplicate(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            String text = current.getMessage();
            if (text != null) {
                String lower = text.toLowerCase();
                if (lower.contains("duplicate") || lower.contains("unique index") || text.contains("23505")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    static ConsultationView view(ConsultationRecordEntity row) {
        return new ConsultationView(
                EmrIds.text(row.getId()),
                row.getConsultationNo(),
                row.getEmrCategory(),
                EmrIds.text(row.getEncounterId()),
                EmrIds.text(row.getRegistrationId()),
                EmrIds.text(row.getPatientId()),
                EmrIds.text(row.getDoctorId()),
                EmrIds.text(row.getDepartmentId()),
                row.getChiefComplaint(),
                row.getPresentIllness(),
                row.getPastHistory(),
                row.getPhysicalExam(),
                row.getInitialDiagnosis(),
                row.getNote(),
                row.getStatus(),
                EmrIds.text(row.getEmrRecordId()),
                EmrIds.text(row.getAiGenerationId()),
                row.getVersion() == null ? 0 : row.getVersion(),
                offset(row.getCreatedAt()),
                offset(row.getUpdatedAt())
        );
    }

    public static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static DomainExceptions.ConcurrencyConflictException versionConflict() {
        return DomainExceptions.ConcurrencyConflictException.versionConflict("问诊记录版本冲突，请刷新后重试");
    }

    private static String required(String value, int max, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw new DomainExceptions.ValidationException(label + "长度不能超过" + max);
        }
        return trimmed;
    }

    private static String optional(String value, int max, String label) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw new DomainExceptions.ValidationException(label + "长度不能超过" + max);
        }
        return trimmed;
    }

    private static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private static String messages(Throwable error) {
        StringBuilder messages = new StringBuilder();
        Throwable current = error;
        while (current != null) {
            if (current.getMessage() != null) {
                messages.append(current.getMessage()).append('\n');
            }
            current = current.getCause();
        }
        return messages.toString();
    }
}
