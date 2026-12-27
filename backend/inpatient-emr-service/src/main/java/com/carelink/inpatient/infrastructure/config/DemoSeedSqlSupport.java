package com.carelink.inpatient.infrastructure.config;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
class DemoSeedSqlSupport {
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final long DEMO_DOCTOR_ID = 3001L;
    static final long DEMO_NURSE_ID = 4010L;
    static final long DEMO_ACTOR_ID = 3001L;
    static final long DEMO_ADMIN_USER_ID = 90001L;
    static final long DEMO_DEPT_ID = 1001L;
    static final Set<String> OPTIMISTIC_VERSION_TABLES = Set.of(
            "room", "inpatient_application", "inpatient_encounter", "bed", "bed_assignment",
            "doctor_assignment", "inpatient_order", "order_item", "order_execution_plan",
            "critical_value_alert", "inpatient_discharge", "inpatient_charge_item",
            "emr_record", "emr_archive", "execution_task", "prescription", "consultation_record");
    final JdbcTemplate jdbc;
    final ObjectMapper objectMapper;
    DemoSeedSqlSupport(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }
    long upsert(String table, String keyCondition, Object[] keyArgs, Map<String, Object> values) {
        List<Long> ids = jdbc.query(
                "SELECT id FROM " + table + " WHERE " + keyCondition + " ORDER BY id LIMIT 1",
                (rs, rowNum) -> rs.getLong(1),
                keyArgs
        );
        List<String> columns = new ArrayList<>(values.keySet());
        if (!ids.isEmpty()) {
            long id = ids.get(0);
            boolean optimisticVersioned = OPTIMISTIC_VERSION_TABLES.contains(table);
            List<String> assignments = new ArrayList<>();
            List<Object> args = new ArrayList<>();
            for (String column : columns) {
                if (optimisticVersioned && "version".equals(column)) {
                    continue;
                }
                assignments.add(column + " = ?");
                args.add(values.get(column));
            }
            if (optimisticVersioned) {
                assignments.add("version = COALESCE(version, 0) + 1");
            }
            // 演示种子行 created_at 随业务时点派生一并更新，旧库重种可自愈；乐观锁 version 在更新时递增
            String setClause = assignments.isEmpty() ? "id = id" : String.join(", ", assignments);
            String sql = "UPDATE " + table + " SET " + setClause + " WHERE id = ?";
            args.add(id);
            jdbc.update(sql, args.toArray());
            return id;
        }
        long id = IdWorker.getId();
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" (id");
        StringBuilder placeholders = new StringBuilder("?");
        List<Object> args = new ArrayList<>();
        args.add(id);
        for (String column : columns) {
            sql.append(", ").append(column);
            placeholders.append(", ?");
            args.add(values.get(column));
        }
        sql.append(") VALUES (").append(placeholders).append(")");
        jdbc.update(sql.toString(), args.toArray());
        return id;
    }

    long upsertBySeedNumber(
            String table, String column, String prefix, int sequence, String legacyNo,
            Map<String, Object> values) {
        // 编号前缀变更（医嘱 ORD→YZ、出院 DC→CY）后，存量种子行仍按旧前缀查重并迁移为新号。
        String legacyPrefix = switch (prefix) {
            case "YZ" -> "ORD";
            case "CY" -> "DC";
            default -> prefix;
        };
        return upsert(table,
                "(" + column + " LIKE ? OR " + column + " LIKE ? OR " + column + " = ?)",
                new Object[]{DemoSeedNumbers.tailPattern(prefix, sequence),
                        DemoSeedNumbers.tailPattern(legacyPrefix, sequence), legacyNo},
                values);
    }

    Long seedEncounterId(int seedIndex, String legacyInpatientNo) {
        return queryId(
                "SELECT id FROM inpatient_encounter WHERE inpatient_no LIKE ? OR inpatient_no = ? ORDER BY id LIMIT 1",
                DemoSeedNumbers.tailPattern("IP", DemoSeedNumbers.inpatientSequence(seedIndex)),
                legacyInpatientNo);
    }

    static String legacyCodeOf(String code) {
        return switch (code) {
            case "GUIDE-CAP-2026" -> "DEMO-GUIDE-CAP";
            case "DRUG-KB-BETA-LACTAM" -> "DEMO-DRUG-BETA";
            case "QC-RULE-EMR-TIMEOUT" -> "DEMO-QC-TIMEOUT";
            case "SKILL-EMR-ROUTING" -> "DEMO-SKILL-EMR";
            case "SKILL-ORDER-REVIEW" -> "DEMO-SKILL-ORDER";
            case "SKILL-PATHWAY-LEGACY" -> "DEMO-SKILL-LEGACY";
            default -> code;
        };
    }

    LocalDateTime queryTime(String sql, Object... args) {
        List<java.sql.Timestamp> rows = jdbc.query(sql,
                (rs, rowNum) -> rs.getTimestamp(1), args);
        return rows.isEmpty() || rows.get(0) == null ? null : rows.get(0).toLocalDateTime();
    }

    Long queryId(String sql, Object... args) {
        List<Long> rows = jdbc.query(sql, (rs, rowNum) -> rs.getLong(1), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    long queryLong(String sql, Object... args) {
        Long value = queryId(sql, args);
        return value == null ? 0L : value;
    }

    String queryString(String sql, Object... args) {
        List<String> rows = jdbc.query(sql, (rs, rowNum) -> rs.getString(1), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    static BigDecimal money(BigDecimal quantity, BigDecimal unitPrice) {
        return quantity.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);
    }

    static LocalDate today() {
        return LocalDate.now(SHANGHAI);
    }

    static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    static LocalDateTime shanghaiAt(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute)
                .atZone(SHANGHAI)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    static LocalDateTime earliest(LocalDateTime... times) {
        LocalDateTime result = null;
        for (LocalDateTime time : times) {
            if (time != null && (result == null || time.isBefore(result))) {
                result = time;
            }
        }
        return result;
    }

    static String sha256Hex(String text) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    void upsertNursingTask(
            long planId,
            long encounterId,
            long wardId,
            String taskType,
            String title,
            String description,
            Long assignedNurseId,
            String shiftCode,
            LocalDateTime plannedAt,
            String status,
            LocalDateTime startedAt,
            LocalDateTime executedAt,
            String executionNote,
            String skipReason,
            int highRisk,
            BigDecimal points,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "plan_id", planId,
                "encounter_id", encounterId,
                "ward_id", wardId,
                "task_type", taskType,
                "title", title,
                "description", description,
                "assigned_nurse_id", assignedNurseId,
                "shift_code", shiftCode,
                "planned_at", plannedAt,
                "status", status,
                "started_at", startedAt,
                "executed_at", executedAt,
                "execution_note", executionNote,
                "result_json", null,
                "skip_reason", skipReason,
                "high_risk", highRisk,
                "double_check_by", null,
                "double_check_at", null,
                "points", points,
                "created_by", DEMO_NURSE_ID,
                "created_at", DemoSeedTimes.earlier(plannedAt.minusHours(1), now.minusMinutes(5)),
                "updated_by", DEMO_NURSE_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("execution_task", "plan_id = ?", new Object[]{planId}, values);
    }
    String writeJson(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("JSON 内容无法保存");
        }
    }
}
record DemoSection(String code, String title, String content) {
}
record EmrRef(long recordId, long versionId, String hash) {
}
