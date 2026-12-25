package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.config.ConfigJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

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

/**
 * 本地演示全模块业务场景种子：
 * 仅在 demo-auth-enabled + seed.enabled + local-stub 装配，由 DemoMockScenarioRunner 在启动与重置时调用。
 * 所有演示行均按业务自然键幂等 upsert，重置时覆盖回基线字段且不物理删除用户新建的数据。
 */
@Component
@ConditionalOnProperty(name = "carelink.security.demo-auth-enabled", havingValue = "true")
@ConditionalOnExpression("'${carelink.seed.enabled:false}' == 'true' and '${carelink.integration.mode:local-stub}' == 'local-stub'")
public class DemoFullScenarioSeeder {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long DEMO_DOCTOR_ID = 3001L;
    private static final long DEMO_NURSE_ID = 4010L;
    private static final long DEMO_ACTOR_ID = 3001L;
    private static final long DEMO_ADMIN_USER_ID = 90001L;
    private static final long DEMO_DEPT_ID = 1001L;
    /**
     * 含数值型乐观锁 version 列的表；注意 rag_knowledge_doc.version 为业务版本号（VARCHAR），
     * 不得递增；无 version 列的表（配置/子表等）自然跳过。
     */
    private static final Set<String> OPTIMISTIC_VERSION_TABLES = Set.of(
            "room",
            "inpatient_application",
            "inpatient_encounter",
            "bed",
            "bed_assignment",
            "doctor_assignment",
            "inpatient_order",
            "order_item",
            "order_execution_plan",
            "critical_value_alert",
            "inpatient_discharge",
            "inpatient_charge_item",
            "emr_record",
            "emr_archive",
            "execution_task",
            "prescription",
            "consultation_record"
    );

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public DemoFullScenarioSeeder(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void seedAll() {
        LocalDateTime now = nowUtc();
        LocalDate today = today();
        Long wardId = queryId("SELECT id FROM ward WHERE ward_code = ?", "W01");
        if (wardId == null) {
            return;
        }
        seedRooms(wardId, now);
        seedAllergyBaseline(now);
        seedApplicationsEncountersBedsAndAssignments(wardId, today, now);
        seedDoctorAssignments(now);
        seedOrders(today, now);
        seedCriticalValues(now);
        seedDischargeAndCharges(today, now);
        seedEmrSamples(today, now);
        seedCopdEmrSamples(today, now);
        seedConfigAndRag(wardId, now);
        seedExtraNursingTasks(today, now);
        seedOutpatientExtras(today, now);
        reconcileBedOccupancy(now);
    }

    /**
     * 幽灵双占床清理（种子重启覆盖的兜底）：演示期间转床/加床后重启，种子把
     * encounter 拉回种子床并重占该床，而用户转到的床仍 OCCUPIED 指向同一
     * encounter，床位图上一患者占两床。此处以最新 ACTIVE/RESERVED 分配为准
     * （started_at/reserved_at/created_at 最新者保留），其余分配 RELEASED、
     * 其余床位释放，encounter 的 ward/room/bed 与保留分配对齐；已出院/不存在
     * encounter 占用的床一并释放。保证一患者一床、一床一患者，重启可重复执行。
     */
    private void reconcileBedOccupancy(LocalDateTime now) {
        List<Map<String, Object>> assignments = jdbc.queryForList(
                "SELECT a.id, a.encounter_id, a.bed_id, a.ward_id, a.room_id, a.status, "
                        + "a.started_at, a.reserved_at, a.created_at "
                        + "FROM bed_assignment a JOIN inpatient_encounter e ON e.id = a.encounter_id "
                        + "WHERE a.status IN ('ACTIVE', 'RESERVED') "
                        + "AND e.status IN ('IN_HOSPITAL', 'PRE_ADMISSION', 'PENDING_DISCHARGE')");
        assignments.sort((left, right) -> {
            int byTime = assignmentTime(right).compareTo(assignmentTime(left));
            if (byTime != 0) {
                return byTime;
            }
            return Long.compare(((Number) right.get("id")).longValue(),
                    ((Number) left.get("id")).longValue());
        });
        Map<Long, Map<String, Object>> winnerByEncounter = new LinkedHashMap<>();
        Map<Long, Map<String, Object>> winnerByBed = new LinkedHashMap<>();
        for (Map<String, Object> assignment : assignments) {
            long encounterId = ((Number) assignment.get("encounter_id")).longValue();
            long bedId = ((Number) assignment.get("bed_id")).longValue();
            if (winnerByEncounter.containsKey(encounterId) || winnerByBed.containsKey(bedId)) {
                jdbc.update("UPDATE bed_assignment SET status = 'RELEASED', ended_at = ?, "
                                + "ended_by = ?, updated_by = ?, updated_at = ?, "
                                + "version = COALESCE(version, 0) + 1 WHERE id = ?",
                        now, DEMO_NURSE_ID, DEMO_NURSE_ID, now,
                        ((Number) assignment.get("id")).longValue());
                if (!winnerByEncounter.containsKey(encounterId)) {
                    // 该患者最新分配的床已被另一患者最新分配占用：清其床位指向，避免双占。
                    jdbc.update("UPDATE inpatient_encounter SET bed_id = NULL, room_id = NULL, "
                                    + "updated_at = ?, version = COALESCE(version, 0) + 1 WHERE id = ?",
                            now, encounterId);
                    winnerByEncounter.put(encounterId, assignment);
                }
                continue;
            }
            winnerByEncounter.put(encounterId, assignment);
            winnerByBed.put(bedId, assignment);
        }
        for (Map<String, Object> winner : winnerByBed.values()) {
            long encounterId = ((Number) winner.get("encounter_id")).longValue();
            long bedId = ((Number) winner.get("bed_id")).longValue();
            jdbc.update("UPDATE inpatient_encounter SET bed_id = ?, room_id = ?, ward_id = ?, "
                            + "updated_at = ?, version = COALESCE(version, 0) + 1 "
                            + "WHERE id = ? AND (bed_id IS NULL OR bed_id <> ? OR room_id IS NULL OR room_id <> ?)",
                    bedId, winner.get("room_id"), winner.get("ward_id"), now, encounterId,
                    bedId, winner.get("room_id"));
            String bedStatus = "RESERVED".equals(winner.get("status")) ? "RESERVED" : "OCCUPIED";
            jdbc.update("UPDATE bed SET status = ?, current_encounter_id = ?, updated_by = ?, "
                            + "updated_at = ?, version = COALESCE(version, 0) + 1 WHERE id = ? "
                            + "AND archived_at IS NULL",
                    bedStatus, encounterId, DEMO_NURSE_ID, now, bedId);
        }
        // 非保留床仍指向某 encounter（含已出院/已删除）即幽灵占用，释放回可用
        // （清洁/维修/锁定状态只清指向，不改状态本身）。
        List<Map<String, Object>> beds = jdbc.queryForList(
                "SELECT id, status, current_encounter_id FROM bed WHERE current_encounter_id IS NOT NULL");
        for (Map<String, Object> bed : beds) {
            long bedId = ((Number) bed.get("id")).longValue();
            long encounterId = ((Number) bed.get("current_encounter_id")).longValue();
            Map<String, Object> winner = winnerByBed.get(bedId);
            if (winner != null
                    && ((Number) winner.get("encounter_id")).longValue() == encounterId) {
                continue;
            }
            String status = String.valueOf(bed.get("status"));
            String released = ("OCCUPIED".equals(status) || "RESERVED".equals(status))
                    ? "AVAILABLE" : status;
            jdbc.update("UPDATE bed SET status = ?, current_encounter_id = NULL, updated_by = ?, "
                            + "updated_at = ?, version = COALESCE(version, 0) + 1 WHERE id = ?",
                    released, DEMO_NURSE_ID, now, bedId);
        }
    }

    private static LocalDateTime assignmentTime(Map<String, Object> assignment) {
        for (String key : List.of("started_at", "reserved_at", "created_at")) {
            Object value = assignment.get(key);
            if (value instanceof java.sql.Timestamp timestamp) {
                return timestamp.toLocalDateTime();
            }
            if (value instanceof LocalDateTime dateTime) {
                return dateTime;
            }
        }
        return LocalDateTime.MIN;
    }

    // ---------------------------------------------------------------------
    // 3.1 房间与床位
    // ---------------------------------------------------------------------

    private void seedRooms(long wardId, LocalDateTime now) {
        Long single = queryId("SELECT id FROM room_type WHERE type_code = ?", "SINGLE");
        Long twin = queryId("SELECT id FROM room_type WHERE type_code = ?", "DOUBLE");
        if (single == null || twin == null) {
            return;
        }
        upsertRoom(wardId, "501", twin, "5F", now);
        upsertRoom(wardId, "502", twin, "5F", now);
        upsertRoom(wardId, "503", single, "5F", now);
        upsertRoom(wardId, "504", twin, "5F", now);
        upsertRoom(wardId, "505", single, "5F", now);
    }

    private long upsertRoom(long wardId, String roomNo, long roomTypeId, String floorNo, LocalDateTime now) {
        Map<String, Object> values = row(
                "ward_id", wardId,
                "room_no", roomNo,
                "room_type_id", roomTypeId,
                "floor_no", floorNo,
                "gender_restriction", "MIXED",
                "isolation_level", "NONE",
                "status", "ACTIVE",
                "created_by", DEMO_ACTOR_ID,
                "created_at", now,
                "updated_by", DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return upsert("room", "ward_id = ? AND room_no = ?", new Object[]{wardId, roomNo}, values);
    }

    private void seedAllergyBaseline(LocalDateTime now) {
        upsertAllergyProfile(10001L, "NONE_KNOWN", DEMO_ACTOR_ID, now, now);
        upsertAllergyProfile(10002L, "UNKNOWN", null, null, now);
        upsertAllergyProfile(10005L, "HAS_ALLERGY", DEMO_ACTOR_ID, now, now);
        upsertPatientAllergy(
                10005L, "青霉素", "重度皮疹", "SEVERE", "CONFIRMED",
                DEMO_ACTOR_ID, now, now
        );
        upsertPatientAllergy(
                10005L, "头孢克洛", "待核实药物过敏史", "MODERATE", "PENDING",
                DEMO_ACTOR_ID, null, now
        );
    }

    private void upsertAllergyProfile(
            long patientId,
            String status,
            Long reviewedBy,
            LocalDateTime reviewedAt,
            LocalDateTime now
    ) {
        Long existing = queryId("SELECT patient_id FROM allergy_profile WHERE patient_id = ?", patientId);
        if (existing == null) {
            jdbc.update(
                    "INSERT INTO allergy_profile (patient_id, allergy_status, reviewed_by, reviewed_at, version, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                    patientId, status, reviewedBy, reviewedAt, 1, now
            );
            return;
        }
        jdbc.update(
                "UPDATE allergy_profile SET allergy_status = ?, reviewed_by = ?, reviewed_at = ?, version = COALESCE(version, 0) + 1, updated_at = ? WHERE patient_id = ?",
                status, reviewedBy, reviewedAt, now, patientId
        );
    }

    private void upsertPatientAllergy(
            long patientId,
            String allergenName,
            String reaction,
            String severity,
            String status,
            long recordedBy,
            LocalDateTime reviewedAt,
            LocalDateTime now
    ) {
        Long existing = queryId(
                "SELECT id FROM patient_allergy WHERE patient_id = ? AND allergen_name = ? ORDER BY id LIMIT 1",
                patientId, allergenName
        );
        Long reviewedBy = reviewedAt == null ? null : DEMO_ACTOR_ID;
        if (existing == null) {
            jdbc.update(
                    "INSERT INTO patient_allergy (id, patient_id, allergy_type, allergen_name, reaction, severity, source_type, status, recorded_by, reviewed_by, reviewed_at, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    IdWorker.getId(), patientId, "DRUG", allergenName, reaction, severity,
                    "STAFF_RECORDED", status, recordedBy, reviewedBy, reviewedAt, now, now
            );
            return;
        }
        jdbc.update(
                "UPDATE patient_allergy SET patient_id = ?, allergy_type = ?, allergen_name = ?, reaction = ?, severity = ?, source_type = ?, status = ?, recorded_by = ?, reviewed_by = ?, reviewed_at = ?, updated_at = ? WHERE id = ?",
                patientId, "DRUG", allergenName, reaction, severity,
                "STAFF_RECORDED", status, recordedBy, reviewedBy, reviewedAt, now, existing
        );
    }

    // ---------------------------------------------------------------------
    // 3.2 / 3.3 患者、申请、住院记录、床位与医生分配
    // ---------------------------------------------------------------------

    private void seedApplicationsEncountersBedsAndAssignments(long wardId, LocalDate today, LocalDateTime now) {
        Map<String, Long> roomIds = new LinkedHashMap<>();
        for (String roomNo : List.of("501", "502", "503", "504", "505")) {
            roomIds.put(roomNo, queryId(
                    "SELECT id FROM room WHERE ward_id = ? AND room_no = ? ORDER BY id LIMIT 1",
                    wardId, roomNo
            ));
        }
        if (roomIds.values().stream().anyMatch(id -> id == null)) {
            return;
        }
        Long careLevel1 = queryId("SELECT id FROM care_level WHERE level_code = ?", "LEVEL_1");
        Long careLevel2 = queryId("SELECT id FROM care_level WHERE level_code = ?", "LEVEL_2");

        // 入出院申请（8 条，覆盖 DRAFT/SUBMITTED/ACCEPTED/ADMITTED/REJECTED/CANCELLED）
        long app1 = upsertApplication("ZYSQ-DEMO-001", 10001L, "INTERNAL", "J18.9", "社区获得性肺炎",
                "本地演示预置在院患者", "NORMAL", "STABLE", "EMPLOYEE_MI", "ADMITTED",
                shanghaiAt(today.minusDays(2), 8, 30), shanghaiAt(today.minusDays(2), 8, 50), null, null, null, null, now);
        long app2 = upsertApplication("ZYSQ-DEMO-002", 10002L, "INTERNAL", "R50.9", "发热待查",
                "发热伴咳嗽待查，申请住院进一步评估", "URGENT", "STABLE", null, "SUBMITTED",
                shanghaiAt(today, 7, 30), null, null, null, null, null, now);
        upsertApplication("ZYSQ-DEMO-003", 10005L, "INTERNAL", "J44.1", "慢性阻塞性肺疾病急性加重",
                "慢阻肺急性加重，拟住院治疗（演示草稿）", "NORMAL", "SERIOUS", "RESIDENT_MI", "DRAFT",
                null, null, null, null, null, null, now);
        long app4 = upsertApplication("ZYSQ-DEMO-004", 10002L, "INTERNAL", "J18.9", "社区获得性肺炎",
                "社区获得性肺炎，已接收并预留床位（预住院）", "URGENT", "STABLE", null, "ACCEPTED",
                shanghaiAt(today, 6, 30), shanghaiAt(today, 7, 10), null, null, null, null, now);
        upsertApplication("ZYSQ-DEMO-005", 10004L, "INTERNAL", "R07.4", "胸痛待查",
                "胸痛待查，申请住院评估", "URGENT", "SERIOUS", "SELF_PAY", "REJECTED",
                shanghaiAt(today.minusDays(1), 16, 0), null,
                shanghaiAt(today.minusDays(1), 16, 25), "当前病区无隔离床位，建议转入急诊留观", null, null, now);
        upsertApplication("ZYSQ-DEMO-006", 10001L, "INTERNAL", "I10", "高血压3级",
                "血压控制不佳，拟住院调整方案（已取消）", "NORMAL", "STABLE", "EMPLOYEE_MI", "CANCELLED",
                shanghaiAt(today.minusDays(2), 15, 0), null, null, null,
                shanghaiAt(today.minusDays(2), 16, 0), "患者家属取消住院申请", now);
        long app7 = upsertApplication("ZYSQ-DEMO-007", 10005L, "INTERNAL", "J44.1", "慢性阻塞性肺疾病急性加重",
                "慢阻肺急性加重，需住院抗感染及平喘治疗", "URGENT", "SERIOUS", "RESIDENT_MI", "ADMITTED",
                shanghaiAt(today.minusDays(1), 8, 20), shanghaiAt(today.minusDays(1), 8, 40), null, null, null, null, now);
        long app8 = upsertApplication("ZYSQ-DEMO-008", 10004L, "EMERGENCY", "I24.9", "非ST段抬高型急性冠脉综合征",
                "胸痛，心电图及心肌酶提示 NSTEMI，急诊收住院", "EMERGENCY", "CRITICAL", "EMPLOYEE_MI", "ADMITTED",
                shanghaiAt(today.minusDays(1), 10, 0), shanghaiAt(today.minusDays(1), 10, 15), null, null, null, null, now);

        Long bed50101 = upsertBed(wardId, roomIds.get("501"), "501-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50102 = upsertBed(wardId, roomIds.get("501"), "501-02", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50201 = upsertBed(wardId, roomIds.get("502"), "502-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50202 = upsertBed(wardId, roomIds.get("502"), "502-02", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50301 = upsertBed(wardId, roomIds.get("503"), "503-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50401 = upsertBed(wardId, roomIds.get("504"), "504-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50402 = upsertBed(wardId, roomIds.get("504"), "504-02", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50501 = upsertBed(wardId, roomIds.get("505"), "505-01", "AVAILABLE", null, 0, null, null, null, now);

        // 住院记录：既有 IP-DEMO-001 + 新增 IP-DEMO-002/003 + 预住院 IP-DEMO-PRE-001
        LocalDateTime admission1 = shanghaiAt(today.minusDays(2), 9, 0);
        LocalDateTime admission2 = shanghaiAt(today.minusDays(1), 9, 0);
        LocalDateTime admission3 = shanghaiAt(today.minusDays(1), 11, 0);
        long e1 = upsertEncounter("IP-DEMO-001", app1, 10001L, wardId, roomIds.get("501"), bed50101,
                DEMO_DOCTOR_ID, null, DEMO_NURSE_ID, careLevel1,
                "ELECTIVE", "J18.9", "社区获得性肺炎", "IN_HOSPITAL",
                admission1, today.plusDays(3), "EMPLOYEE_MI", "STABLE", now);
        long pre = upsertEncounter("IP-DEMO-PRE-001", app4, 10002L, wardId, roomIds.get("503"), bed50301,
                3002L, null, 4012L, careLevel2,
                "ELECTIVE", "J18.9", "社区获得性肺炎", "PRE_ADMISSION",
                null, today.plusDays(3), null, "STABLE", now);
        long e2 = upsertEncounter("IP-DEMO-002", app7, 10005L, wardId, roomIds.get("502"), bed50201,
                DEMO_DOCTOR_ID, 3002L, 4012L, careLevel2,
                "EMERGENCY", "J44.1", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL",
                admission2, today.plusDays(4), "RESIDENT_MI", "SERIOUS", now);
        long e3 = upsertEncounter("IP-DEMO-003", app8, 10004L, wardId, roomIds.get("502"), bed50202,
                DEMO_DOCTOR_ID, null, DEMO_NURSE_ID, careLevel1,
                "EMERGENCY", "I24.9", "非ST段抬高型急性冠脉综合征", "IN_HOSPITAL",
                admission3, today.plusDays(1), "EMPLOYEE_MI", "CRITICAL", now);

        // 入出院申请回填当前住院记录
        jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", e1, app1);
        jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", pre, app4);
        jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", e2, app7);
        jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", e3, app8);

        // 床位状态恢复
        upsertBed(wardId, roomIds.get("501"), "501-01", "OCCUPIED", e1, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("501"), "501-02", "AVAILABLE", null, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("502"), "502-01", "OCCUPIED", e2, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("502"), "502-02", "OCCUPIED", e3, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("503"), "503-01", "RESERVED", pre, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("504"), "504-01", "CLEANING", null, 0, null, null, "终末消毒中", now);
        upsertBed(wardId, roomIds.get("504"), "504-02", "MAINTENANCE", null, 0, null, null, "设备维修中", now);
        upsertBed(wardId, roomIds.get("505"), "505-01", "AVAILABLE", null, 1, "院感封控演示锁定", null, null, now);

        // 床位分配：三名在院患者 ACTIVE ADMISSION（started_at 对齐入院时间），预住院患者 RESERVED ADMISSION
        upsertBedAssignment(e1, bed50101, wardId, roomIds.get("501"), "ADMISSION", "ACTIVE",
                now, admission1, null, "本地演示预置在院患者", DEMO_NURSE_ID);
        upsertBedAssignment(e2, bed50201, wardId, roomIds.get("502"), "ADMISSION", "ACTIVE",
                now, admission2, null, "慢阻肺急性加重收住院", DEMO_NURSE_ID);
        upsertBedAssignment(e3, bed50202, wardId, roomIds.get("502"), "ADMISSION", "ACTIVE",
                now, admission3, null, "急性冠脉综合征收住院", DEMO_NURSE_ID);
        upsertBedAssignment(pre, bed50301, wardId, roomIds.get("503"), "ADMISSION", "RESERVED",
                now, null, null, "预住院预留床位", DEMO_NURSE_ID);
    }

    private long upsertApplication(
            String applyNo,
            long patientId,
            String sourceType,
            String diagnosisCode,
            String diagnosisName,
            String admissionReason,
            String priority,
            String severity,
            String insuranceType,
            String status,
            LocalDateTime submittedAt,
            LocalDateTime acceptedAt,
            LocalDateTime rejectedAt,
            String rejectReason,
            LocalDateTime cancelledAt,
            String cancelReason,
            LocalDateTime now
    ) {
        Long acceptedBy = acceptedAt == null ? null : DEMO_NURSE_ID;
        Map<String, Object> values = row(
                "apply_no", applyNo,
                "patient_id", patientId,
                "source_visit_id", null,
                "source_type", sourceType,
                "applicant_doctor_id", DEMO_DOCTOR_ID,
                "applicant_department_id", DEMO_DEPT_ID,
                "target_department_id", DEMO_DEPT_ID,
                "preliminary_diagnosis_code", diagnosisCode,
                "preliminary_diagnosis_name", diagnosisName,
                "admission_reason", admissionReason,
                "priority", priority,
                "expected_care_level_id", null,
                "preferred_room_type_id", null,
                "isolation_required", 0,
                "isolation_type", null,
                "status", status,
                "submitted_at", submittedAt,
                "accepted_at", acceptedAt,
                "accepted_by", acceptedBy,
                "rejected_at", rejectedAt,
                "reject_reason", rejectReason,
                "cancelled_at", cancelledAt,
                "cancel_reason", cancelReason,
                "current_encounter_id", null,
                "green_channel", 0,
                "missing_info_flag", 0,
                "severity", severity,
                "insurance_type", insuranceType,
                "insurance_overridden", 0,
                "source_registration_id", null,
                "created_by", DEMO_ACTOR_ID,
                "created_at", now,
                "updated_by", DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return upsert("inpatient_application", "apply_no = ?", new Object[]{applyNo}, values);
    }

    private long upsertEncounter(
            String inpatientNo,
            long applicationId,
            long patientId,
            long wardId,
            long roomId,
            long bedId,
            Long attendingDoctorId,
            Long residentDoctorId,
            Long primaryNurseId,
            Long careLevelId,
            String admissionType,
            String diagnosisCode,
            String diagnosisName,
            String status,
            LocalDateTime admissionTime,
            LocalDate expectedDischargeDate,
            String insuranceType,
            String severity,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "inpatient_no", inpatientNo,
                "application_id", applicationId,
                "patient_id", patientId,
                "source_visit_id", null,
                "admitting_department_id", DEMO_DEPT_ID,
                "ward_id", wardId,
                "room_id", roomId,
                "bed_id", bedId,
                "attending_doctor_id", attendingDoctorId,
                "resident_doctor_id", residentDoctorId,
                "primary_nurse_id", primaryNurseId,
                "care_level_id", careLevelId,
                "admission_type", admissionType,
                "admission_diagnosis_code", diagnosisCode,
                "admission_diagnosis_name", diagnosisName,
                "status", status,
                "admission_time", admissionTime,
                "expected_discharge_date", expectedDischargeDate,
                "discharge_time", null,
                "close_reason", null,
                "replaced_by_encounter_id", null,
                "reissue_reason", null,
                "insurance_type", insuranceType,
                "severity", severity,
                "source_registration_id", null,
                "created_by", DEMO_ACTOR_ID,
                "created_at", now,
                "updated_by", DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return upsert("inpatient_encounter", "inpatient_no = ?", new Object[]{inpatientNo}, values);
    }

    private long upsertBed(
            long wardId,
            long roomId,
            String bedNo,
            String status,
            Long currentEncounterId,
            int locked,
            String lockReason,
            LocalDateTime cleaningUntil,
            String remark,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "ward_id", wardId,
                "room_id", roomId,
                "bed_no", bedNo,
                "bed_type", "STANDARD",
                "status", status,
                "is_added_bed", 0,
                "current_encounter_id", currentEncounterId,
                "cleaning_until", cleaningUntil,
                "remark", remark,
                "is_locked", locked,
                "lock_reason", lockReason,
                "archived_at", null,
                "created_by", DEMO_ACTOR_ID,
                "created_at", now,
                "updated_by", DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return upsert("bed", "room_id = ? AND bed_no = ?", new Object[]{roomId, bedNo}, values);
    }

    private void upsertBedAssignment(
            long encounterId,
            long bedId,
            long wardId,
            long roomId,
            String assignmentType,
            String status,
            LocalDateTime reservedAt,
            LocalDateTime startedAt,
            LocalDateTime endedAt,
            String reason,
            long assignedBy
    ) {
        LocalDateTime now = nowUtc();
        Map<String, Object> values = row(
                "encounter_id", encounterId,
                "bed_id", bedId,
                "ward_id", wardId,
                "room_id", roomId,
                "assignment_type", assignmentType,
                "status", status,
                "reason", reason,
                "recommendation_id", null,
                "assigned_by", assignedBy,
                "reserved_at", reservedAt,
                "started_at", startedAt,
                "ended_at", endedAt,
                "ended_by", null,
                "approval_level", "HEAD_NURSE",
                "secondary_approved_by", null,
                "secondary_approved_at", null,
                "created_by", DEMO_NURSE_ID,
                "created_at", now,
                "updated_by", DEMO_NURSE_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("bed_assignment",
                "encounter_id = ? AND bed_id = ? AND assignment_type = ?",
                new Object[]{encounterId, bedId, assignmentType}, values);
    }

    private void seedDoctorAssignments(LocalDateTime now) {
        Long e1 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-001");
        Long e2 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-002");
        Long e3 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-003");
        for (Long encounterId : List.of(e1, e2, e3)) {
            if (encounterId == null) {
                continue;
            }
            upsertDoctorAssignment(encounterId, DEMO_DOCTOR_ID, "ATTENDING", "ACTIVE",
                    null, "演示主治医生接诊", now.minusDays(1), now);
        }
        if (e1 != null) {
            upsertDoctorAssignment(e1, 3003L, "CONSULTANT", "ENDED",
                    now.minusDays(1), "既往会诊分配（历史展示）", now.minusDays(2), now);
        }
    }

    private void upsertDoctorAssignment(
            long encounterId,
            long doctorId,
            String role,
            String status,
            LocalDateTime endedAt,
            String reason,
            LocalDateTime assignedAt,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "encounter_id", encounterId,
                "doctor_id", doctorId,
                "role", role,
                "status", status,
                "source", "MANUAL",
                "recommendation_id", null,
                "workload_snapshot", null,
                "reason", reason,
                "assigned_by", DEMO_ACTOR_ID,
                "assigned_at", assignedAt,
                "ended_at", endedAt,
                "created_by", DEMO_ACTOR_ID,
                "created_at", now,
                "updated_by", DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("doctor_assignment",
                "encounter_id = ? AND doctor_id = ? AND role = ?",
                new Object[]{encounterId, doctorId, role}, values);
    }

    // ---------------------------------------------------------------------
    // 3.4 医嘱、明细与执行计划
    // ---------------------------------------------------------------------

    private void seedOrders(LocalDate today, LocalDateTime now) {
        Long e1 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-001");
        Long e2 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-002");
        if (e1 == null || e2 == null) {
            return;
        }
        BigDecimal nsPrice = new BigDecimal("5.00");
        BigDecimal croPrice = new BigDecimal("38.50");

        long activeOrder = upsertOrder(
                "ORD-DEMO-001-ACTIVE", e1, "LONG", "ACTIVE",
                now.minusHours(2), shanghaiAt(today, 8, 0), null, null, null,
                now.minusHours(1), DEMO_NURSE_ID, null, null, null, null, null, now
        );
        long nsItem = upsertOrderItem(activeOrder, "DRUG-NS250", "DRUG", "0.9%氯化钠注射液 250ml",
                BigDecimal.ONE, "袋", nsPrice, "250ml", "ml", "QD", "IVGTT", 3, 0, 0, null, "ACTIVE", null, now);
        long croItem = upsertOrderItem(activeOrder, "DRUG-CRO2G", "DRUG", "注射用头孢曲松钠 2g",
                BigDecimal.ONE, "瓶", croPrice, "2g", "g", "QD", "IVGTT", 3, 1, 0, null, "ACTIVE", null, now);
        upsertPlan(activeOrder, croItem, today, shanghaiAt(today, 9, 0), 1, "DAILY", BigDecimal.ONE, "TASK_CREATED", now);
        upsertPlan(activeOrder, nsItem, today, shanghaiAt(today, 9, 0), 1, "DAILY", BigDecimal.ONE, "TASK_CREATED", now);

        long draftOrder = upsertOrder(
                "ORD-DEMO-001-DRAFT", e1, "LONG", "DRAFT",
                null, shanghaiAt(today, 8, 0), null, null, null,
                null, null, null, null, null, null, null, now
        );
        upsertOrderItem(draftOrder, "DRUG-ATORVA20", "DRUG", "阿托伐他汀钙片 20mg",
                BigDecimal.ONE, "盒", new BigDecimal("12.00"), "20mg", "mg", "QN", "PO", 7, 0, 0, null, "ACTIVE", null, now);

        long pendingOrder = upsertOrder(
                "ORD-DEMO-001-PENDING", e1, "STAT", "PENDING_VERIFY",
                now.minusMinutes(30), now.minusMinutes(30), null, null, null,
                null, null, null, null, null, null, null, now
        );
        upsertOrderItem(pendingOrder, "LAB-CBC-CRP", "LAB", "血常规+CRP",
                BigDecimal.ONE, "次", new BigDecimal("80.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);

        long returnedOrder = upsertOrder(
                "ORD-DEMO-001-RETURNED", e1, "LONG", "RETURNED",
                now.minusHours(2), now.minusHours(2), null, null, null,
                null, null, now.minusHours(1), DEMO_NURSE_ID, "剂量与说明书不符，请核对后重开", null, null, now
        );
        upsertOrderItem(returnedOrder, "TRT-NEB", "TREATMENT", "雾化吸入治疗",
                BigDecimal.ONE, "次", new BigDecimal("30.00"), null, null, "BID", "INHALE", 3, 0, 0, null, "ACTIVE", null, now);

        long stoppedOrder = upsertOrder(
                "ORD-DEMO-001-STOPPED", e1, "LONG", "STOPPED",
                now.minusDays(2), now.minusDays(2), now.minusHours(3), DEMO_DOCTOR_ID, "症状好转，按计划停用",
                now.minusDays(2), DEMO_NURSE_ID, null, null, null, null, null, now
        );
        upsertOrderItem(stoppedOrder, "EXAM-CT-CHEST", "EXAM", "胸部CT平扫",
                BigDecimal.ONE, "次", new BigDecimal("280.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);

        long completedOrder = upsertOrder(
                "ORD-DEMO-001-COMPLETED", e1, "STAT", "COMPLETED",
                now.minusDays(1), now.minusDays(1), now.minusDays(1).plusHours(2), null, null,
                now.minusDays(1), DEMO_NURSE_ID, null, null, null, null, null, now
        );
        upsertOrderItem(completedOrder, "LAB-MYO", "LAB", "心肌酶谱",
                BigDecimal.ONE, "次", new BigDecimal("120.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);

        long cancelledOrder = upsertOrder(
                "ORD-DEMO-001-CANCELLED", e1, "PRN", "CANCELLED",
                null, null, null, null, null,
                null, null, null, null, null, now.minusHours(4), "患者拒绝用药，取消临时医嘱", now
        );
        upsertOrderItem(cancelledOrder, "DRUG-IBUPROFEN", "DRUG", "布洛芬缓释胶囊 0.3g",
                BigDecimal.ONE, "盒", new BigDecimal("8.50"), "0.3g", "g", "PRN", "PO", 1, 0, 0, null, "CANCELLED", "医嘱取消", now);

        long consultOrder = upsertOrder(
                "ORD-DEMO-001-CONSULT", e1, "LONG", "ACTIVE",
                now.minusHours(6), now.minusHours(6), null, null, null,
                now.minusHours(5), DEMO_NURSE_ID, null, null, null, null, null, now
        );
        upsertOrderItem(consultOrder, "CONSULT-CARDIO", "CONSULT", "心内科会诊",
                BigDecimal.ONE, "次", new BigDecimal("50.00"), null, null, null, null, null, 0, 0, null, "ACTIVE", null, now);
        upsertOrderItem(consultOrder, "NURSING-CARE-1", "NURSING", "一级护理常规",
                BigDecimal.ONE, "日", new BigDecimal("80.00"), null, null, "QD", null, 3, 0, 0, null, "ACTIVE", null, now);

        // IP-DEMO-002（青霉素过敏）：待校对阿莫西林 + 安全用药 ACTIVE 医嘱
        // 过敏单必须带 startTime：为空时校对先报「开始时间不能为空」，掩盖过敏拦截演示。
        long allergyOrder = upsertOrder(
                "ORD-DEMO-002-ALLERGY", e2, "LONG", "PENDING_VERIFY",
                now.minusMinutes(20), now.minusMinutes(20), null, null, null,
                null, null, null, null, null, null, null, now
        );
        upsertOrderItem(allergyOrder, "DRUG-AMOX-025", "DRUG", "阿莫西林胶囊 0.25g",
                new BigDecimal("2"), "盒", new BigDecimal("18.00"), "0.25g", "g", "TID", "PO", 5, 0, 0, null, "ACTIVE", null, now);

        long safeOrder = upsertOrder(
                "ORD-DEMO-002-SAFE", e2, "LONG", "ACTIVE",
                now.minusDays(1), now.minusDays(1), null, null, null,
                now.minusDays(1), DEMO_NURSE_ID, null, null, null, null, null, now
        );
        upsertOrderItem(safeOrder, "DRUG-IPRA-2ML", "DRUG", "吸入用异丙托溴铵溶液 2ml",
                BigDecimal.ONE, "支", new BigDecimal("15.00"), "2ml", "ml", "TID", "INHALE", 3, 0, 0, null, "ACTIVE", null, now);
    }

    private long upsertOrder(
            String orderNo,
            long encounterId,
            String orderType,
            String status,
            LocalDateTime submittedAt,
            LocalDateTime startTime,
            LocalDateTime stopTime,
            Long stoppedBy,
            String stopReason,
            LocalDateTime verifiedAt,
            Long verifiedBy,
            LocalDateTime rejectedAt,
            Long rejectedBy,
            String rejectReason,
            LocalDateTime cancelledAt,
            String cancelReason,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "order_no", orderNo,
                "encounter_id", encounterId,
                "doctor_id", DEMO_DOCTOR_ID,
                "order_type", orderType,
                "status", status,
                "source", "MANUAL",
                "related_intent_id", null,
                "start_time", startTime,
                "stop_time", stopTime,
                "stopped_by", stoppedBy,
                "stop_reason", stopReason,
                "submitted_at", submittedAt,
                "cancelled_at", cancelledAt,
                "cancel_reason", cancelReason,
                "verified_by", verifiedBy,
                "verified_at", verifiedAt,
                "rejected_by", rejectedBy,
                "rejected_at", rejectedAt,
                "reject_reason", rejectReason,
                "debt_bypass_flag", 0,
                "is_verbal", 0,
                "created_by", 90003L,
                "created_at", now,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        return upsert("inpatient_order", "order_no = ?", new Object[]{orderNo}, values);
    }

    private long upsertOrderItem(
            long orderId,
            String itemCode,
            String itemType,
            String itemName,
            BigDecimal quantity,
            String unit,
            BigDecimal unitPrice,
            String dosage,
            String dosageUnit,
            String frequencyCode,
            String routeCode,
            Integer durationDays,
            int highRisk,
            int skinTestRequired,
            String skinTestResult,
            String status,
            String cancelReason,
            LocalDateTime now
    ) {
        BigDecimal amount = money(quantity, unitPrice);
        Map<String, Object> values = row(
                "order_id", orderId,
                "item_type", itemType,
                "item_code", itemCode,
                "item_name", itemName,
                "external_item_id", null,
                "specification", null,
                "quantity", quantity,
                "unit", unit,
                "unit_price", unitPrice,
                "amount", amount,
                "dosage", dosage,
                "dosage_unit", dosageUnit,
                "frequency_code", frequencyCode,
                "route_code", routeCode,
                "duration_days", durationDays,
                "detail_json", null,
                "status", status,
                "cancel_reason", cancelReason,
                "high_risk", highRisk,
                "skin_test_required", skinTestRequired,
                "skin_test_result", skinTestResult,
                "created_by", 90003L,
                "created_at", now,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        return upsert("order_item",
                "order_id = ? AND item_code = ?",
                new Object[]{orderId, itemCode}, values);
    }

    private void upsertPlan(
            long orderId,
            long orderItemId,
            LocalDate planDate,
            LocalDateTime plannedTime,
            int sequenceNo,
            String cycleCode,
            BigDecimal plannedQuantity,
            String status,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "order_id", orderId,
                "order_item_id", orderItemId,
                "plan_date", planDate,
                "planned_time", plannedTime,
                "sequence_no", sequenceNo,
                "cycle_code", cycleCode,
                "planned_quantity", plannedQuantity,
                "status", status,
                "created_by", 90003L,
                "created_at", now,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        upsert("order_execution_plan",
                "order_item_id = ? AND plan_date = ? AND sequence_no = ?",
                new Object[]{orderItemId, planDate, sequenceNo}, values);
    }

    // ---------------------------------------------------------------------
    // 3.5 危急值
    // ---------------------------------------------------------------------

    private void seedCriticalValues(LocalDateTime now) {
        Long e1 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-001");
        Long e2 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-002");
        Long e3 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-003");
        if (e1 == null || e2 == null || e3 == null) {
            return;
        }
        // 所有危急值时间均相对当前时间生成，确保任意时刻启动/重置后基线语义一致
        upsertCriticalValue(
                "CVA-DEMO-001", e1, "IP-DEMO-001", "501-01", "PACS",
                "胸部CT示肺栓塞", "肺动脉主干充盈缺损", "无",
                now.minusHours(3), now.minusHours(2), "UNACKED", 1,
                null, null, null, now
        );
        upsertCriticalValue(
                "CVA-DEMO-002", e2, "IP-DEMO-002", "502-01", "LIS",
                "血钾（K+）", "6.8 mmol/L", "3.5-5.3 mmol/L",
                now.minusMinutes(10), now.plusMinutes(30), "UNACKED", 0,
                null, null, null, now
        );
        upsertCriticalValue(
                "CVA-DEMO-003", e1, "IP-DEMO-001", "501-01", "LIS",
                "肌钙蛋白I", "0.85 ng/mL", "0-0.04 ng/mL",
                now.minusHours(5), now.minusHours(4).plusMinutes(30), "ACKED", 0,
                "已立即复查心电图并请心内科会诊，准备抗凝治疗", DEMO_DOCTOR_ID, now.minusHours(4), now
        );
        upsertCriticalValue(
                "CVA-DEMO-004", e3, "IP-DEMO-003", "502-02", "PACS",
                "头颅CT", "未见颅内出血", "正常",
                now.minusDays(2), now.minusDays(2).plusMinutes(30), "CLOSED", 0,
                "已复核心电图及心肌酶，按 NSTEMI 处理", DEMO_DOCTOR_ID, now.minusDays(2).plusMinutes(20), now
        );
    }

    private void upsertCriticalValue(
            String alertNo,
            long encounterId,
            String inpatientNo,
            String bedNo,
            String sourceType,
            String itemName,
            String valueText,
            String refRange,
            LocalDateTime reportedAt,
            LocalDateTime deadlineAt,
            String status,
            int escalated,
            String actionNote,
            Long handledBy,
            LocalDateTime handledAt,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "alert_no", alertNo,
                "encounter_id", encounterId,
                "inpatient_no", inpatientNo,
                "bed_no", bedNo,
                "source_type", sourceType,
                "item_name", itemName,
                "value_text", valueText,
                "ref_range", refRange,
                "reported_at", reportedAt,
                "deadline_at", deadlineAt,
                "status", status,
                "escalated", escalated,
                "action_note", actionNote,
                "handled_by", handledBy,
                "handled_at", handledAt,
                "linked_emr_record_id", null,
                "created_at", now,
                "updated_at", now,
                "version", 0
        );
        upsert("critical_value_alert", "alert_no = ?", new Object[]{alertNo}, values);
    }

    // ---------------------------------------------------------------------
    // 3.6 出院与费用
    // ---------------------------------------------------------------------

    private void seedDischargeAndCharges(LocalDate today, LocalDateTime now) {
        Long e1 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-001");
        Long e3 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-003");
        if (e1 == null || e3 == null) {
            return;
        }
        upsertDischarge(e3, today.plusDays(1), now);

        LocalDate twoDaysAgo = today.minusDays(2);
        LocalDate yesterday = today.minusDays(1);
        upsertCharge("BED:" + e1 + ":" + twoDaysAgo, e1, "BED_DAILY", null,
                "BED-DAILY", "床位费", BigDecimal.ONE, "日", new BigDecimal("120.00"), twoDaysAgo,
                "UNBILLED", null, null, null, null, null, null, now);
        upsertCharge("CARE:" + e1 + ":" + twoDaysAgo, e1, "CARE_DAILY", null,
                "CARE-DAILY", "护理费", BigDecimal.ONE, "日", new BigDecimal("80.00"), twoDaysAgo,
                "UNBILLED", null, null, null, null, null, null, now);
        upsertCharge("ORDER:" + e1 + ":SUBMITTED-LAB", e1, "ORDER_ITEM", null,
                "LAB-CBC-CRP", "血常规+CRP", BigDecimal.ONE, "次", new BigDecimal("80.00"), yesterday,
                "SUBMITTED", "EXT-DEMO-001-1", "SETTLE-DEMO-001-1", null,
                now.minusHours(1), null, null, now);
        upsertCharge("ORDER:" + e1 + ":SETTLED-LAB", e1, "ORDER_ITEM", null,
                "LAB-MYO", "心肌酶谱", BigDecimal.ONE, "次", new BigDecimal("120.00"), yesterday,
                "SETTLED", "EXT-DEMO-001-2", "SETTLE-DEMO-001-2", "PAY-DEMO-SETTLE-1",
                now.minusDays(1), now.minusDays(1).plusHours(1), null, now);
        upsertCharge("ORDER:" + e1 + ":VOID-EXAM", e1, "ORDER_ITEM", null,
                "EXAM-CT-CHEST", "胸部CT平扫", BigDecimal.ONE, "次", new BigDecimal("280.00"), yesterday,
                "VOID", null, null, null, null, null, "重复计费，作废重开", now);

        upsertCharge("BED:" + e3 + ":" + yesterday, e3, "BED_DAILY", null,
                "BED-DAILY", "床位费", BigDecimal.ONE, "日", new BigDecimal("120.00"), yesterday,
                "UNBILLED", null, null, null, null, null, null, now);
        upsertCharge("CARE:" + e3 + ":" + yesterday, e3, "CARE_DAILY", null,
                "CARE-DAILY", "护理费", BigDecimal.ONE, "日", new BigDecimal("80.00"), yesterday,
                "UNBILLED", null, null, null, null, null, null, now);
    }

    private void upsertDischarge(long encounterId, LocalDate plannedDate, LocalDateTime now) {
        String dischargeNo = "DC-DEMO-10004-1";
        Map<String, Object> values = row(
                "discharge_no", dischargeNo,
                "encounter_id", encounterId,
                "status", "PLANNED",
                "planned_discharge_date", plannedDate,
                "initiated_by", DEMO_DOCTOR_ID,
                "initiated_at", now.minusHours(1),
                "completed_by", null,
                "completed_at", null,
                "discharge_summary_record_id", null,
                "journey_summary_record_id", null,
                "settlement_no", null,
                "pay_order_no", null,
                "payer_user_id", null,
                "settlement_amount", null,
                "settlement_status", "UNSETTLED",
                "settled_at", null,
                "cancel_reason", null,
                "discharge_type", "IMPROVED",
                "debt_warning", 0,
                "drg_hint", null,
                "follow_up_owner", null,
                "follow_up_phone", null,
                "consent_doc_ref", null,
                "created_by", DEMO_DOCTOR_ID,
                "created_at", now,
                "updated_by", DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("inpatient_discharge", "discharge_no = ?", new Object[]{dischargeNo}, values);
    }

    private void upsertCharge(
            String chargeKey,
            long encounterId,
            String sourceType,
            Long sourceId,
            String itemCode,
            String itemName,
            BigDecimal quantity,
            String unit,
            BigDecimal unitPrice,
            LocalDate chargeDate,
            String status,
            String externalBatchNo,
            String settlementNo,
            String payOrderNo,
            LocalDateTime submittedAt,
            LocalDateTime settledAt,
            String voidReason,
            LocalDateTime now
    ) {
        BigDecimal amount = money(quantity, unitPrice);
        Map<String, Object> values = row(
                "charge_key", chargeKey,
                "encounter_id", encounterId,
                "source_type", sourceType,
                "source_id", sourceId,
                "item_code", itemCode,
                "item_name", itemName,
                "quantity", quantity,
                "unit", unit,
                "unit_price", unitPrice,
                "amount", amount,
                "charge_date", chargeDate,
                "status", status,
                "external_batch_no", externalBatchNo,
                "settlement_no", settlementNo,
                "pay_order_no", payOrderNo,
                "submitted_at", submittedAt,
                "settled_at", settledAt,
                "void_reason", voidReason,
                "self_pay_flag", 0,
                "reimbursable_flag", 1,
                "created_by", DEMO_DOCTOR_ID,
                "created_at", now,
                "updated_by", DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("inpatient_charge_item", "charge_key = ?", new Object[]{chargeKey}, values);
    }

    // ---------------------------------------------------------------------
    // 3.7 IP-DEMO-003 病历/冲突/归档样本
    // ---------------------------------------------------------------------

    private void seedEmrSamples(LocalDate today, LocalDateTime now) {
        Long e3 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-003");
        if (e3 == null) {
            return;
        }
        EmrRef admission = upsertEmrRecord(
                e3, 10004L, "EMR-DEMO-INP-10004-ADM", "ADMISSION", "TPL_ADMISSION",
                "入院记录（急性冠脉综合征）", today.minusDays(1), 1,
                "SIGNED", "SIGNED", "ON_TIME",
                "入院24小时内完成", shanghaiAt(today.minusDays(1), 11, 0).plusHours(24),
                null, now.minusDays(1).minusHours(1), DEMO_DOCTOR_ID, null,
                "SIGNED", List.of(
                        new DemoSection("chiefComplaint", "主诉", "发作性胸痛 1 天。"),
                        new DemoSection("presentIllness", "现病史",
                                "患者 1 天前静息时出现胸骨后压榨样疼痛，持续约 20 分钟，伴大汗、恶心，休息后稍缓解。"),
                        new DemoSection("pastHistory", "既往史",
                                "既往高血压病史 8 年，规律服用氨氯地平；否认糖尿病及药物过敏史。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 36.5℃，脉搏 82 次/分，血压 146/88 mmHg，双肺呼吸音清，心律齐。"),
                        new DemoSection("diagnosis", "初步诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "完善心电图、心肌酶及冠脉评估，予抗血小板、调脂及心电监护治疗。")
                ), now
        );
        upsertEmrRecord(
                e3, 10004L, "EMR-DEMO-INP-10004-FIRST", "FIRST_COURSE", "TPL_FIRST_COURSE",
                "首次病程记录（待主治签审）", today, 1,
                "PENDING_SIGN", "ATTENDING_REVIEW", "ON_TIME",
                "首次病程记录 8 小时内完成", now.plusHours(4),
                null, null, null, null,
                "PENDING_SIGN", List.of(
                        new DemoSection("chiefComplaint", "病例特点",
                                "中年男性，急性起病，发作性胸痛 1 天，心肌酶升高，心电图提示 ST-T 改变。"),
                        new DemoSection("diagnosis", "初步诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "抗血小板、抗凝、调脂稳定斑块，动态复查心肌酶及心电图，请心内科评估介入指征。")
                ), now
        );
        EmrRef round = upsertEmrRecord(
                e3, 10004L, "EMR-DEMO-INP-10004-ROUND", "DAILY_COURSE", "TPL_FIRST_COURSE",
                "日常病程记录（超时缺陷样本）", today.minusDays(1), 1,
                "DRAFT", "RESIDENT_DRAFT", "OVERDUE",
                "日常24小时内完成", now.minusHours(2),
                null, null, null, null,
                "DRAFT", List.of(
                        new DemoSection("chiefComplaint", "病情变化",
                                "患者胸痛较前缓解，夜间偶有胸闷，无呼吸困难。"),
                        new DemoSection("diagnosis", "目前诊断", "急性心肌梗死（待修正）"),
                        new DemoSection("treatmentPlan", "处理计划",
                                "继续抗血小板及调脂治疗，监测心电图及心肌酶变化。")
                ), now
        );
        EmrRef archived = upsertEmrRecord(
                e3, 10004L, "EMR-DEMO-INP-10004-ARCH", "DISCHARGE", "TPL_DISCHARGE",
                "出院小结（已归档）", today.minusDays(2), 1,
                "ARCHIVED", "ARCHIVED", "ON_TIME",
                "出院小结 24 小时内完成", shanghaiAt(today.minusDays(2), 10, 0).plusHours(24),
                null, now.minusDays(2).plusHours(2), DEMO_DOCTOR_ID, now.minusDays(2).plusHours(3),
                "ARCHIVED", List.of(
                        new DemoSection("chiefComplaint", "入院情况",
                                "患者因发作性胸痛 1 天入院，诊断为非ST段抬高型急性冠脉综合征。"),
                        new DemoSection("diagnosis", "出院诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "出院医嘱",
                                "规律双联抗血小板及他汀治疗，1 周后心内科门诊复诊。")
                ), now
        );
        upsertEmrRecord(
                e3, 10004L, "EMR-DEMO-INP-10004-RET", "WARD_ROUND", "TPL_FIRST_COURSE",
                "查房记录（质控退回样本）", today.minusDays(2), 1,
                "DRAFT", "RETURNED_QC", "ON_TIME",
                "查房记录 24 小时内完成", null,
                "诊断依据不充分，请补充心电图与心肌酶结果",
                null, null, null,
                "DRAFT", List.of(
                        new DemoSection("chiefComplaint", "查房病情",
                                "患者今日诉胸痛明显缓解，生命体征平稳。"),
                        new DemoSection("diagnosis", "目前诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "处理计划",
                                "继续当前治疗方案，择期行冠脉评估。")
                ), now
        );

        upsertConflict(round.recordId(), round.versionId(), "diagnosis",
                "急性心肌梗死", "检验/历史病历", "非ST段抬高型急性冠脉综合征",
                "修正诊断为非ST段抬高型急性冠脉综合征", now);
        upsertArchive(
                "ARC-DEMO-10004-1", archived.recordId(), archived.versionId(),
                archived.hash(), now.minusDays(2).plusHours(3), now
        );
    }

    private void seedCopdEmrSamples(LocalDate today, LocalDateTime now) {
        Long e2 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-002");
        if (e2 == null) {
            return;
        }
        upsertEmrRecord(
                e2, 10005L, "EMR-DEMO-INP-10005-ADM", "ADMISSION", "TPL_ADMISSION",
                "入院记录（COPD急性加重）", today.minusDays(1), 1,
                "SIGNED", "SIGNED", "ON_TIME",
                "入院24小时内完成", shanghaiAt(today.minusDays(1), 9, 0).plusHours(24),
                null, now.minusDays(1), DEMO_DOCTOR_ID, null,
                "SIGNED", List.of(
                        new DemoSection("chiefComplaint", "主诉", "咳嗽、咳痰伴气促加重 3 天。"),
                        new DemoSection("presentIllness", "现病史",
                                "患者 3 天前受凉后咳嗽、咳黄痰，伴活动后气促明显加重，夜间不能平卧，无胸痛及咯血。"),
                        new DemoSection("pastHistory", "既往史",
                                "慢性阻塞性肺疾病病史 4 年，既往有青霉素过敏史；否认高血压、糖尿病。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 37.8℃，脉搏 96 次/分，呼吸 24 次/分，血压 142/86 mmHg，SpO2 92%（鼻导管吸氧 2L/min），双肺呼吸音粗，可闻及散在哮鸣音。"),
                        new DemoSection("diagnosis", "初步诊断", "慢性阻塞性肺疾病急性加重（J44.1）"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "予吸入支气管舒张剂、控制性氧疗，完善血气分析、血常规、胸部影像及电解质检查。")
                ), now
        );
        upsertEmrRecord(
                e2, 10005L, "EMR-DEMO-INP-10005-ROUND", "DAILY_COURSE", "TPL_FIRST_COURSE",
                "日常病程记录（入院第2天）", today, 1,
                "SIGNED", "SIGNED", "ON_TIME",
                "日常24小时内完成", now.plusHours(8),
                null, now, DEMO_DOCTOR_ID, null,
                "SIGNED", List.of(
                        new DemoSection("chiefComplaint", "病情变化",
                                "患者气促较入院时减轻，咳嗽、咳痰减少，夜间可平卧。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 37.3℃，脉搏 88 次/分，呼吸 20 次/分，血压 132/80 mmHg，SpO2 95%（鼻导管吸氧 2L/min），双肺呼吸音粗，哮鸣音较前减少。"),
                        new DemoSection("diagnosis", "目前诊断", "慢性阻塞性肺疾病急性加重（J44.1）"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "继续吸入支气管舒张剂及控制性氧疗，复查血钾 6.8 mmol/L 报危急值，待复核并请上级医师评估。")
                ), now
        );
    }

    private EmrRef upsertEmrRecord(
            long encounterId,
            long patientId,
            String recordNo,
            String recordType,
            String templateCode,
            String title,
            LocalDate recordDate,
            int recordSeq,
            String status,
            String reviewStage,
            String qcStatus,
            String dueRule,
            LocalDateTime dueAt,
            String qcReturnReason,
            LocalDateTime signedAt,
            Long signedBy,
            LocalDateTime archivedAt,
            String versionStatus,
            List<DemoSection> contentSections,
            LocalDateTime now
    ) {
        long templateId = queryLong("SELECT id FROM emr_template WHERE code = ? ORDER BY id DESC LIMIT 1", templateCode);
        String templateVersion = queryString(
                "SELECT template_version FROM emr_template WHERE code = ? ORDER BY id DESC LIMIT 1",
                templateCode
        );
        if (templateVersion == null || templateVersion.isBlank()) {
            templateVersion = "1.0";
        }
        ObjectNode content = objectMapper.createObjectNode();
        ArrayNode sections = content.putArray("sections");
        StringBuilder plainBuilder = new StringBuilder();
        for (DemoSection section : contentSections) {
            sections.addObject()
                    .put("code", section.code())
                    .put("title", section.title())
                    .put("content", section.content());
            if (!plainBuilder.isEmpty()) {
                plainBuilder.append('\n');
            }
            plainBuilder.append(section.title()).append("：").append(section.content());
        }
        String contentJson = ConfigJson.write(objectMapper, content);
        String plainText = plainBuilder.toString();
        String contentHash = sha256Hex(contentJson);

        Map<String, Object> recordValues = row(
                "record_no", recordNo,
                "encounter_id", encounterId,
                "patient_id", patientId,
                "emr_category", "INPATIENT",
                "registration_id", null,
                "record_type", recordType,
                "title", title,
                "record_date", recordDate,
                "record_seq", recordSeq,
                "template_id", templateId,
                "template_version", templateVersion,
                "author_doctor_id", DEMO_DOCTOR_ID,
                "department_id", DEMO_DEPT_ID,
                "status", status,
                "creation_source", "MANUAL",
                "signed_at", signedAt,
                "signed_by", signedBy,
                "archived_at", archivedAt,
                "void_reason", null,
                "review_stage", reviewStage,
                "due_rule", dueRule,
                "due_at", dueAt,
                "qc_status", qcStatus,
                "qc_return_reason", qcReturnReason,
                "created_by", 90003L,
                "created_at", now,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        long recordId = upsert("emr_record", "record_no = ?", new Object[]{recordNo}, recordValues);

        Map<String, Object> versionValues = row(
                "record_id", recordId,
                "version_no", 1,
                "content_json", contentJson,
                "plain_text", plainText,
                "content_hash", contentHash,
                "source", "MANUAL",
                "change_reason", null,
                "ai_generation_id", null,
                "based_on_version_id", null,
                "version_status", versionStatus,
                "diff_segments_json", null,
                "created_by", 90003L,
                "created_at", now
        );
        long versionId = upsert("emr_record_version",
                "record_id = ? AND version_no = ?",
                new Object[]{recordId, 1}, versionValues);
        jdbc.update("UPDATE emr_record SET current_version_id = ?, updated_at = ? WHERE id = ?", versionId, now, recordId);
        return new EmrRef(recordId, versionId, contentHash);
    }

    private void upsertConflict(
            long recordId,
            long versionId,
            String sectionCode,
            String wrongText,
            String sourceLabel,
            String actualFact,
            String suggestedFix,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "record_id", recordId,
                "version_id", versionId,
                "section_code", sectionCode,
                "wrong_text", wrongText,
                "source_label", sourceLabel,
                "actual_fact", actualFact,
                "suggested_fix", suggestedFix,
                "resolved", 0,
                "resolved_by", null,
                "resolved_at", null,
                "created_at", now
        );
        upsert("emr_conflict",
                "record_id = ? AND section_code = ? AND wrong_text = ?",
                new Object[]{recordId, sectionCode, wrongText}, values);
    }

    private void upsertArchive(
            String archiveNo,
            long recordId,
            long versionId,
            String contentHash,
            LocalDateTime archivedAt,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "archive_no", archiveNo,
                "record_id", recordId,
                "version_id", versionId,
                "archive_type", "JSON",
                "content_hash", contentHash,
                "storage_uri", null,
                "file_id", null,
                "archive_scope", "SINGLE",
                "status", "ACTIVE",
                "archived_by", DEMO_DOCTOR_ID,
                "archived_at", archivedAt,
                "tool_call_id", null,
                "superseded_by_archive_id", null,
                "qc_revision_notice", 0,
                "created_by", DEMO_DOCTOR_ID,
                "created_at", now,
                "updated_by", DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("emr_archive", "archive_no = ?", new Object[]{archiveNo}, values);
    }

    // ---------------------------------------------------------------------
    // 3.8 病区高级配置与 RAG
    // ---------------------------------------------------------------------

    private void seedConfigAndRag(long wardId, LocalDateTime now) {
        String layoutJson = "{\"scale\":1,\"rooms\":[{\"roomNo\":\"501\",\"x\":60,\"y\":60,\"w\":200,\"h\":120},"
                + "{\"roomNo\":\"502\",\"x\":300,\"y\":60,\"w\":220,\"h\":140}]}";
        upsert("ward_floor_layout",
                "ward_id = ? AND floor_code = ? AND layout_version = ?",
                new Object[]{wardId, "5F", 1},
                row(
                        "ward_id", wardId,
                        "floor_code", "5F",
                        "layout_version", 1,
                        "layout_json", layoutJson,
                        "is_active", 1,
                        "updated_by", DEMO_ADMIN_USER_ID,
                        "created_at", now,
                        "updated_at", now
                ));

        long zone1 = upsert("nurse_zone", "ward_id = ? AND zone_code = ?",
                new Object[]{wardId, "Z01"},
                row(
                        "ward_id", wardId,
                        "zone_code", "Z01",
                        "zone_name", "一病区责任组",
                        "primary_nurse_id", DEMO_NURSE_ID,
                        "primary_nurse_name", "护士长",
                        "allow_solo_high_risk", 0,
                        "status", "ACTIVE",
                        "created_at", now,
                        "updated_at", now
                ));
        long zone2 = upsert("nurse_zone", "ward_id = ? AND zone_code = ?",
                new Object[]{wardId, "Z02"},
                row(
                        "ward_id", wardId,
                        "zone_code", "Z02",
                        "zone_name", "二病区责任组",
                        "primary_nurse_id", 4011L,
                        "primary_nurse_name", "4011",
                        "allow_solo_high_risk", 1,
                        "status", "ACTIVE",
                        "created_at", now,
                        "updated_at", now
                ));
        upsertZoneRoom(zone1, wardId, "501");
        upsertZoneRoom(zone1, wardId, "502");
        upsertZoneRoom(zone1, wardId, "503");
        upsertZoneRoom(zone2, wardId, "504");
        upsertZoneRoom(zone2, wardId, "505");

        upsertRagDoc(
                "DEMO-GUIDE-CAP", "社区获得性肺炎抗感染诊疗指南（演示）", "GUIDELINE", "2026.1",
                "社区获得性肺炎经验性抗感染治疗、疗效评估与抗菌药物合理使用要点（本地演示知识）。",
                "1001,1002", "[\"J18.9\"]", "[\"抗感染\",\"过敏\"]", new BigDecimal("0.95"),
                "1001", "demo_cap", 12, "ACTIVE", now
        );
        upsertRagDoc(
                "DEMO-DRUG-BETA", "β-内酰胺类抗菌药物皮试与过敏警示（演示）", "DRUG_KB", "2026.1",
                "β-内酰胺类抗菌药物用药前过敏史核对、皮试与交叉过敏风险提示（本地演示知识）。",
                "1001,1002", "[\"J18.9\"]", "[\"过敏\",\"皮试\",\"抗菌药物\"]", new BigDecimal("0.90"),
                "1001", "demo_drug_beta", 8, "ACTIVE", now
        );
        upsertRagDoc(
                "DEMO-QC-TIMEOUT", "病历书写时效质控规则（演示草稿）", "QC_RULE", "1.0",
                "入院记录、首次病程记录、日常病程记录书写与签审时限质控规则（演示草稿）。",
                "1001,1002", "[]", "[\"质控\",\"超时\"]", new BigDecimal("0.85"),
                "1001", "demo_qc", 4, "DRAFT", now
        );

        upsertRagSkill(
                "DEMO-SKILL-EMR", "病历生成知识路由", "按病历生成场景路由到指南类知识文档，辅助生成结构化病历草稿。",
                "[\"肺炎\",\"入院记录\",\"病程记录\"]",
                "{\"scenes\":[\"EMR_GENERATION\"],\"sourceTypes\":[\"GUIDELINE\"]}",
                5, new BigDecimal("0.65"), "ACTIVE", now
        );
        upsertRagSkill(
                "DEMO-SKILL-ORDER", "医嘱预审知识路由", "按医嘱预审场景路由到药品知识库与指南，提示过敏及相互作用风险。",
                "[\"医嘱\",\"用药\",\"过敏\"]",
                "{\"scenes\":[\"ORDER_REVIEW\"],\"sourceTypes\":[\"DRUG_KB\",\"GUIDELINE\"]}",
                5, new BigDecimal("0.60"), "ACTIVE", now
        );
        upsertRagSkill(
                "DEMO-SKILL-LEGACY", "旧版路径推荐路由（演示停用）", "历史临床路径推荐路由配置，保留用于配置页停用状态展示。",
                "[\"路径\",\"推荐\"]",
                "{\"scenes\":[\"PATHWAY_REVIEW\"],\"sourceTypes\":[\"GUIDELINE\"]}",
                3, new BigDecimal("0.50"), "DISABLED", now
        );
    }

    private void upsertZoneRoom(long zoneId, long wardId, String roomNo) {
        Long roomId = queryId(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = ? ORDER BY id LIMIT 1",
                wardId, roomNo
        );
        if (roomId == null) {
            return;
        }
        upsert("nurse_zone_room", "zone_id = ? AND room_id = ?",
                new Object[]{zoneId, roomId},
                row("zone_id", zoneId, "room_id", roomId, "room_no", roomNo));
    }

    private void upsertRagDoc(
            String docCode,
            String title,
            String sourceType,
            String version,
            String abstractText,
            String departmentScope,
            String icdCodesJson,
            String riskTagsJson,
            BigDecimal authorityScore,
            String ownerDept,
            String chromaCollection,
            int chunkCount,
            String status,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "doc_code", docCode,
                "doc_title", title,
                "source_type", sourceType,
                "version", version,
                "abstract_text", abstractText,
                "department_scope", departmentScope,
                "icd_codes_json", icdCodesJson,
                "risk_tags_json", riskTagsJson,
                "authority_score", authorityScore,
                "owner_dept", ownerDept,
                "storage_uri", null,
                "file_id", null,
                "chroma_collection", chromaCollection,
                "chunk_count", chunkCount,
                "status", status,
                "uploaded_by", DEMO_ADMIN_USER_ID,
                "maintained_by", DEMO_ADMIN_USER_ID,
                "created_at", now,
                "updated_at", now
        );
        upsert("rag_knowledge_doc", "doc_code = ? AND version = ?",
                new Object[]{docCode, version}, values);
    }

    private void upsertRagSkill(
            String skillCode,
            String skillName,
            String abstractText,
            String triggerKeywordsJson,
            String ragScopeJson,
            int topK,
            BigDecimal minScore,
            String status,
            LocalDateTime now
    ) {
        Map<String, Object> values = row(
                "skill_code", skillCode,
                "skill_name", skillName,
                "abstract_text", abstractText,
                "trigger_keywords_json", triggerKeywordsJson,
                "rag_scope_json", ragScopeJson,
                "top_k", topK,
                "min_score", minScore,
                "status", status,
                "maintained_by", DEMO_ADMIN_USER_ID,
                "created_at", now,
                "updated_at", now
        );
        upsert("rag_skill", "skill_code = ?", new Object[]{skillCode}, values);
    }

    // ---------------------------------------------------------------------
    // 3.9 跨患者护理任务（9920001..9920004）
    // ---------------------------------------------------------------------

    private void seedExtraNursingTasks(LocalDate today, LocalDateTime now) {
        Long wardId = queryId("SELECT id FROM ward WHERE ward_code = ?", "W01");
        Long e2 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-002");
        Long e3 = queryId("SELECT id FROM inpatient_encounter WHERE inpatient_no = ?", "IP-DEMO-003");
        if (wardId == null || e2 == null || e3 == null) {
            return;
        }
        upsertNursingTask(9920001L, e2, wardId, "MONITORING", "慢阻肺患者血氧饱和度监测",
                null, 4012L, "DAY", shanghaiAt(today, 9, 10), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.00"), now);
        upsertNursingTask(9920002L, e2, wardId, "EDUCATION", "吸入装置使用宣教",
                "指导患者正确掌握吸入装置使用方法", 4012L, "DAY", shanghaiAt(today, 9, 30), "COMPLETED",
                shanghaiAt(today, 9, 35), shanghaiAt(today, 9, 45),
                "已演示并确认患者掌握吸入装置使用方法", null, 0, new BigDecimal("0.80"), now);
        upsertNursingTask(9920003L, e3, wardId, "MEDICATION", "抗血小板药物给药核对",
                "高危药品双人核对后给药", 4012L, "DAY", shanghaiAt(today, 10, 30), "ASSIGNED",
                null, null, null, null, 1, new BigDecimal("1.50"), now);
        upsertNursingTask(9920004L, e3, wardId, "NURSING_CARE", "待分派：心电监护护理",
                "待护士长派工示范", null, "DAY", shanghaiAt(today, 15, 30), "PENDING",
                null, null, null, null, 0, new BigDecimal("1.20"), now);
    }

    private void upsertNursingTask(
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
                "created_at", now,
                "updated_by", DEMO_NURSE_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("execution_task", "plan_id = ?", new Object[]{planId}, values);
    }

    // ---------------------------------------------------------------------
    // 3.10 门诊历史处方与问诊草稿
    // ---------------------------------------------------------------------

    private void seedOutpatientExtras(LocalDate today, LocalDateTime now) {
        LocalDateTime visitDay = shanghaiAt(today.minusDays(3), 9, 0);
        Map<String, Object> rxValues = row(
                "prescription_no", "CF-DEMO-60004-1",
                "registration_id", 60004L,
                "patient_id", 10005L,
                "doctor_id", DEMO_DOCTOR_ID,
                "department_id", DEMO_DEPT_ID,
                "diagnosis", "急性支气管炎（演示历史处方）",
                "exam_order_id", null,
                "previous_prescription_no", null,
                "pharmacy_status", "DISPENSED",
                "pay_order_no", "PAY-DEMO-60004-1",
                "pay_status", "PAID",
                "payer_user_id", 10005L,
                "refund_no", null,
                "shortages", null,
                "check_in_time", visitDay,
                "call_time", visitDay.plusMinutes(10),
                "arrive_time", visitDay.plusMinutes(10),
                "review_result", "PASS",
                "review_remark", "审方通过，已发药",
                "return_reason", null,
                "pharmacist_id", 3006L,
                "dispensed_at", visitDay.plusMinutes(40),
                "created_at", now,
                "updated_at", now,
                "version", 0
        );
        long rxId = upsert("prescription", "prescription_no = ?",
                new Object[]{"CF-DEMO-60004-1"}, rxValues);
        upsert("prescription_item", "prescription_id = ? AND drug_id = ?",
                new Object[]{rxId, 5L},
                row(
                        "prescription_id", rxId,
                        "drug_id", 5L,
                        "drug_name", "阿莫西林胶囊",
                        "drug_usage", "每次1粒，每日3次",
                        "drug_number", new BigDecimal("2"),
                        "drug_price", new BigDecimal("18.00"),
                        "amount", new BigDecimal("36.00")
                ));

        Map<String, Object> consultValues = row(
                "consultation_no", "WZ-DEMO-60004-1",
                "emr_category", "OUTPATIENT",
                "encounter_id", null,
                "registration_id", 60004L,
                "patient_id", 10005L,
                "doctor_id", DEMO_DOCTOR_ID,
                "department_id", DEMO_DEPT_ID,
                "chief_complaint", "咳嗽、喘息加重 2 天",
                "present_illness", "患者 2 天前受凉后咳嗽、喘息加重，夜间明显，活动后气促。",
                "past_history", "既往支气管哮喘病史 4 年，季节性发作；青霉素过敏。",
                "physical_exam", "体温 36.6℃，脉搏 88 次/分，血压 132/80 mmHg，双肺可闻及散在哮鸣音。",
                "initial_diagnosis", "支气管哮喘急性发作",
                "note", "建议完善肺功能检查，予解痉平喘及抗炎治疗。",
                "status", "SAVED",
                "emr_record_id", null,
                "ai_generation_id", null,
                "created_by", DEMO_DOCTOR_ID,
                "created_at", now,
                "updated_by", DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        upsert("consultation_record", "consultation_no = ?",
                new Object[]{"WZ-DEMO-60004-1"}, consultValues);
    }

    // ---------------------------------------------------------------------
    // 通用 JDBC upsert 与时间工具
    // ---------------------------------------------------------------------

    private long upsert(String table, String keyCondition, Object[] keyArgs, Map<String, Object> values) {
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
                if ("created_at".equals(column)) {
                    continue;
                }
                if (optimisticVersioned && "version".equals(column)) {
                    continue;
                }
                assignments.add(column + " = ?");
                args.add(values.get(column));
            }
            if (optimisticVersioned) {
                assignments.add("version = COALESCE(version, 0) + 1");
            }
            // created_at 保留首次写入值避免审计漂移；乐观锁 version 在更新时递增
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

    private Long queryId(String sql, Object... args) {
        List<Long> rows = jdbc.query(sql, (rs, rowNum) -> rs.getLong(1), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long queryLong(String sql, Object... args) {
        Long value = queryId(sql, args);
        return value == null ? 0L : value;
    }

    private String queryString(String sql, Object... args) {
        List<String> rows = jdbc.query(sql, (rs, rowNum) -> rs.getString(1), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    private static BigDecimal money(BigDecimal quantity, BigDecimal unitPrice) {
        return quantity.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);
    }

    private static LocalDate today() {
        return LocalDate.now(SHANGHAI);
    }

    private static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    private static LocalDateTime shanghaiAt(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute)
                .atZone(SHANGHAI)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    private static String sha256Hex(String text) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private record DemoSection(String code, String title, String content) {
    }

    private record EmrRef(long recordId, long versionId, String hash) {
    }
}
