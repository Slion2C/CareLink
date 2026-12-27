package com.carelink.inpatient.infrastructure.config;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
class DemoInpatientBaseSeeder {
    private final DemoSeedSqlSupport support;
    DemoInpatientBaseSeeder(DemoSeedSqlSupport support) {
        this.support = support;
    }
    void reconcileBedOccupancy(LocalDateTime now) {
        List<Map<String, Object>> assignments = support.jdbc.queryForList(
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
                support.jdbc.update("UPDATE bed_assignment SET status = 'RELEASED', ended_at = ?, "
                                + "ended_by = ?, updated_by = ?, updated_at = ?, "
                                + "version = COALESCE(version, 0) + 1 WHERE id = ?",
                        now, DemoSeedSqlSupport.DEMO_NURSE_ID, DemoSeedSqlSupport.DEMO_NURSE_ID, now,
                        ((Number) assignment.get("id")).longValue());
                if (!winnerByEncounter.containsKey(encounterId)) {
                    // 该患者最新分配的床已被另一患者最新分配占用：清其床位指向，避免双占。
                    support.jdbc.update("UPDATE inpatient_encounter SET bed_id = NULL, room_id = NULL, "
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
            support.jdbc.update("UPDATE inpatient_encounter SET bed_id = ?, room_id = ?, ward_id = ?, "
                            + "updated_at = ?, version = COALESCE(version, 0) + 1 "
                            + "WHERE id = ? AND (bed_id IS NULL OR bed_id <> ? OR room_id IS NULL OR room_id <> ?)",
                    bedId, winner.get("room_id"), winner.get("ward_id"), now, encounterId,
                    bedId, winner.get("room_id"));
            String bedStatus = "RESERVED".equals(winner.get("status")) ? "RESERVED" : "OCCUPIED";
            support.jdbc.update("UPDATE bed SET status = ?, current_encounter_id = ?, updated_by = ?, "
                            + "updated_at = ?, version = COALESCE(version, 0) + 1 WHERE id = ? "
                            + "AND archived_at IS NULL",
                    bedStatus, encounterId, DemoSeedSqlSupport.DEMO_NURSE_ID, now, bedId);
        }
        // 非保留床仍指向某 encounter（含已出院/已删除）即幽灵占用，释放回可用
        // （清洁/维修/锁定状态只清指向，不改状态本身）。
        List<Map<String, Object>> beds = support.jdbc.queryForList(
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
            support.jdbc.update("UPDATE bed SET status = ?, current_encounter_id = NULL, updated_by = ?, "
                            + "updated_at = ?, version = COALESCE(version, 0) + 1 WHERE id = ?",
                    released, DemoSeedSqlSupport.DEMO_NURSE_ID, now, bedId);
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

    void seedRooms(long wardId, LocalDateTime now) {
        Long single = support.queryId("SELECT id FROM room_type WHERE type_code = ?", "SINGLE");
        Long twin = support.queryId("SELECT id FROM room_type WHERE type_code = ?", "DOUBLE");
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
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "ward_id", wardId,
                "room_no", roomNo,
                "room_type_id", roomTypeId,
                "floor_no", floorNo,
                "gender_restriction", "MIXED",
                "isolation_level", "NONE",
                "status", "ACTIVE",
                "created_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "created_at", now,
                "updated_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return support.upsert("room", "ward_id = ? AND room_no = ?", new Object[]{wardId, roomNo}, values);
    }

    void seedAllergyBaseline(LocalDateTime now) {
        upsertAllergyProfile(10001L, "NONE_KNOWN", DemoSeedSqlSupport.DEMO_ACTOR_ID, now, now);
        upsertAllergyProfile(10002L, "UNKNOWN", null, null, now);
        upsertAllergyProfile(10005L, "HAS_ALLERGY", DemoSeedSqlSupport.DEMO_ACTOR_ID, now, now);
        upsertPatientAllergy(
                10005L, "青霉素", "重度皮疹", "SEVERE", "CONFIRMED",
                DemoSeedSqlSupport.DEMO_ACTOR_ID, now, now
        );
        upsertPatientAllergy(
                10005L, "头孢克洛", "待核实药物过敏史", "MODERATE", "PENDING",
                DemoSeedSqlSupport.DEMO_ACTOR_ID, null, now
        );
    }

    private void upsertAllergyProfile(
            long patientId,
            String status,
            Long reviewedBy,
            LocalDateTime reviewedAt,
            LocalDateTime now
    ) {
        Long existing = support.queryId("SELECT patient_id FROM allergy_profile WHERE patient_id = ?", patientId);
        if (existing == null) {
            support.jdbc.update(
                    "INSERT INTO allergy_profile (patient_id, allergy_status, reviewed_by, reviewed_at, version, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                    patientId, status, reviewedBy, reviewedAt, 1, now
            );
            return;
        }
        support.jdbc.update(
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
        Long existing = support.queryId(
                "SELECT id FROM patient_allergy WHERE patient_id = ? AND allergen_name = ? ORDER BY id LIMIT 1",
                patientId, allergenName
        );
        Long reviewedBy = reviewedAt == null ? null : DemoSeedSqlSupport.DEMO_ACTOR_ID;
        if (existing == null) {
            support.jdbc.update(
                    "INSERT INTO patient_allergy (id, patient_id, allergy_type, allergen_name, reaction, severity, source_type, status, recorded_by, reviewed_by, reviewed_at, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    IdWorker.getId(), patientId, "DRUG", allergenName, reaction, severity,
                    "STAFF_RECORDED", status, recordedBy, reviewedBy, reviewedAt, now, now
            );
            return;
        }
        support.jdbc.update(
                "UPDATE patient_allergy SET patient_id = ?, allergy_type = ?, allergen_name = ?, reaction = ?, severity = ?, source_type = ?, status = ?, recorded_by = ?, reviewed_by = ?, reviewed_at = ?, updated_at = ? WHERE id = ?",
                patientId, "DRUG", allergenName, reaction, severity,
                "STAFF_RECORDED", status, recordedBy, reviewedBy, reviewedAt, now, existing
        );
    }

    void seedApplicationsEncountersBedsAndAssignments(long wardId, LocalDate today, LocalDateTime now) {
        Map<String, Long> roomIds = new LinkedHashMap<>();
        for (String roomNo : List.of("501", "502", "503", "504", "505")) {
            roomIds.put(roomNo, support.queryId(
                    "SELECT id FROM room WHERE ward_id = ? AND room_no = ? ORDER BY id LIMIT 1",
                    wardId, roomNo
            ));
        }
        if (roomIds.values().stream().anyMatch(id -> id == null)) {
            return;
        }
        Long careLevel1 = support.queryId("SELECT id FROM care_level WHERE level_code = ?", "LEVEL_1");
        Long careLevel2 = support.queryId("SELECT id FROM care_level WHERE level_code = ?", "LEVEL_2");

        // 入出院申请（8 条，覆盖 DRAFT/SUBMITTED/ACCEPTED/ADMITTED/REJECTED/CANCELLED）
        long app1 = upsertApplication(1, "ZYSQ-DEMO-001", 10001L, "INTERNAL", "J18.9", "社区获得性肺炎",
                "社区获得性肺炎收住院治疗", "NORMAL", "STABLE", "EMPLOYEE_MI", "ADMITTED",
                DemoSeedSqlSupport.shanghaiAt(today.minusDays(2), 8, 30), DemoSeedSqlSupport.shanghaiAt(today.minusDays(2), 8, 50), null, null, null, null, now);
        long app2 = upsertApplication(2, "ZYSQ-DEMO-002", 10006L, "INTERNAL", "R50.9", "发热待查",
                "发热伴咳嗽待查，申请住院进一步评估", "URGENT", "STABLE", null, "SUBMITTED",
                DemoSeedTimes.pastCapped(DemoSeedSqlSupport.shanghaiAt(today, 7, 30), now, 50), null, null, null, null, null, now);
        upsertApplication(3, "ZYSQ-DEMO-003", 10007L, "INTERNAL", "J44.1", "慢性阻塞性肺疾病急性加重",
                "慢阻肺急性加重，拟住院治疗", "NORMAL", "SERIOUS", "RESIDENT_MI", "DRAFT",
                null, null, null, null, null, null, now);
        long app4 = upsertApplication(4, "ZYSQ-DEMO-004", 10002L, "INTERNAL", "J18.9", "社区获得性肺炎",
                "社区获得性肺炎，已接收并预留床位（预住院）", "URGENT", "STABLE", null, "ACCEPTED",
                DemoSeedTimes.pastCapped(DemoSeedSqlSupport.shanghaiAt(today, 6, 30), now, 110),
                DemoSeedTimes.pastCapped(DemoSeedSqlSupport.shanghaiAt(today, 7, 10), now, 70), null, null, null, null, now);
        upsertApplication(5, "ZYSQ-DEMO-005", 10004L, "INTERNAL", "R07.4", "胸痛待查",
                "胸痛待查，申请住院评估", "URGENT", "SERIOUS", "SELF_PAY", "REJECTED",
                DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 16, 0), null,
                DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 16, 25), "当前病区无隔离床位，建议转入急诊留观", null, null, now);
        upsertApplication(6, "ZYSQ-DEMO-006", 10001L, "INTERNAL", "I10", "高血压3级",
                "血压控制不佳，拟住院调整方案（已取消）", "NORMAL", "STABLE", "EMPLOYEE_MI", "CANCELLED",
                DemoSeedSqlSupport.shanghaiAt(today.minusDays(2), 15, 0), null, null, null,
                DemoSeedSqlSupport.shanghaiAt(today.minusDays(2), 16, 0), "患者家属取消住院申请", now);
        long app7 = upsertApplication(7, "ZYSQ-DEMO-007", 10005L, "INTERNAL", "J44.1", "慢性阻塞性肺疾病急性加重",
                "慢阻肺急性加重，需住院抗感染及平喘治疗", "URGENT", "SERIOUS", "RESIDENT_MI", "ADMITTED",
                DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 8, 20), DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 8, 40), null, null, null, null, now);
        long app8 = upsertApplication(8, "ZYSQ-DEMO-008", 10004L, "EMERGENCY", "I24.9", "非ST段抬高型急性冠脉综合征",
                "胸痛，心电图及心肌酶提示 NSTEMI，急诊收住院", "EMERGENCY", "CRITICAL", "EMPLOYEE_MI", "ADMITTED",
                DemoSeedSqlSupport.shanghaiAt(today.minusDays(4), 10, 0), DemoSeedSqlSupport.shanghaiAt(today.minusDays(4), 10, 15), null, null, null, null, now);

        Long bed50101 = upsertBed(wardId, roomIds.get("501"), "501-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50102 = upsertBed(wardId, roomIds.get("501"), "501-02", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50201 = upsertBed(wardId, roomIds.get("502"), "502-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50202 = upsertBed(wardId, roomIds.get("502"), "502-02", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50301 = upsertBed(wardId, roomIds.get("503"), "503-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50401 = upsertBed(wardId, roomIds.get("504"), "504-01", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50402 = upsertBed(wardId, roomIds.get("504"), "504-02", "AVAILABLE", null, 0, null, null, null, now);
        Long bed50501 = upsertBed(wardId, roomIds.get("505"), "505-01", "AVAILABLE", null, 0, null, null, null, now);

        // 住院记录：在院 3 人 + 预住院 1 人（编号见 DemoSeedNumbers.inpatientNo）
        LocalDateTime admission1 = DemoSeedSqlSupport.shanghaiAt(today.minusDays(2), 9, 0);
        LocalDateTime admission2 = DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 9, 0);
        LocalDateTime admission3 = DemoSeedSqlSupport.shanghaiAt(today.minusDays(4), 11, 0);
        long e1 = upsertEncounter(1, "IP-DEMO-001", app1, 10001L, wardId, roomIds.get("501"), bed50101,
                DemoSeedSqlSupport.DEMO_DOCTOR_ID, null, DemoSeedSqlSupport.DEMO_NURSE_ID, careLevel1,
                "ELECTIVE", "J18.9", "社区获得性肺炎", "IN_HOSPITAL",
                admission1, today.plusDays(3), "EMPLOYEE_MI", "STABLE", now);
        long pre = upsertEncounter(4, "IP-DEMO-PRE-001", app4, 10002L, wardId, roomIds.get("503"), bed50301,
                3002L, null, 4012L, careLevel2,
                "ELECTIVE", "J18.9", "社区获得性肺炎", "PRE_ADMISSION",
                null, today.plusDays(3), null, "STABLE", now);
        long e2 = upsertEncounter(2, "IP-DEMO-002", app7, 10005L, wardId, roomIds.get("502"), bed50201,
                DemoSeedSqlSupport.DEMO_DOCTOR_ID, 3002L, 4012L, careLevel2,
                "EMERGENCY", "J44.1", "慢性阻塞性肺疾病急性加重", "IN_HOSPITAL",
                admission2, today.plusDays(4), "RESIDENT_MI", "SERIOUS", now);
        long e3 = upsertEncounter(3, "IP-DEMO-003", app8, 10004L, wardId, roomIds.get("502"), bed50202,
                DemoSeedSqlSupport.DEMO_DOCTOR_ID, null, DemoSeedSqlSupport.DEMO_NURSE_ID, careLevel1,
                "EMERGENCY", "I24.9", "非ST段抬高型急性冠脉综合征", "IN_HOSPITAL",
                admission3, today.plusDays(1), "EMPLOYEE_MI", "CRITICAL", now);

        // 入出院申请回填当前住院记录
        support.jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", e1, app1);
        support.jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", pre, app4);
        support.jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", e2, app7);
        support.jdbc.update("UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?", e3, app8);

        // 床位状态恢复
        upsertBed(wardId, roomIds.get("501"), "501-01", "OCCUPIED", e1, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("501"), "501-02", "AVAILABLE", null, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("502"), "502-01", "OCCUPIED", e2, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("502"), "502-02", "OCCUPIED", e3, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("503"), "503-01", "RESERVED", pre, 0, null, null, null, now);
        upsertBed(wardId, roomIds.get("504"), "504-01", "CLEANING", null, 0, null, null, "终末消毒中", now);
        upsertBed(wardId, roomIds.get("504"), "504-02", "MAINTENANCE", null, 0, null, null, "设备维修中", now);
        upsertBed(wardId, roomIds.get("505"), "505-01", "AVAILABLE", null, 1, "院感封控锁定", null, null, now);

        // 床位分配：三名在院患者 ACTIVE ADMISSION（started_at 对齐入院时间），预住院患者 RESERVED ADMISSION
        upsertBedAssignment(e1, bed50101, wardId, roomIds.get("501"), "ADMISSION", "ACTIVE",
                now, admission1, null, "收住院治疗", DemoSeedSqlSupport.DEMO_NURSE_ID);
        upsertBedAssignment(e2, bed50201, wardId, roomIds.get("502"), "ADMISSION", "ACTIVE",
                now, admission2, null, "慢阻肺急性加重收住院", DemoSeedSqlSupport.DEMO_NURSE_ID);
        upsertBedAssignment(e3, bed50202, wardId, roomIds.get("502"), "ADMISSION", "ACTIVE",
                now, admission3, null, "急性冠脉综合征收住院", DemoSeedSqlSupport.DEMO_NURSE_ID);
        upsertBedAssignment(pre, bed50301, wardId, roomIds.get("503"), "ADMISSION", "RESERVED",
                now, null, null, "预住院预留床位", DemoSeedSqlSupport.DEMO_NURSE_ID);
    }

    private long upsertApplication(
            int seedIndex,
            String legacyApplyNo,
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
        Long acceptedBy = acceptedAt == null ? null : DemoSeedSqlSupport.DEMO_NURSE_ID;
        // 草稿创建时间按业务时点派生：早于提交/拒收/取消，避免展开行时间倒序
        LocalDateTime createdAt = DemoSeedSqlSupport.earliest(submittedAt, acceptedAt, rejectedAt, cancelledAt);
        createdAt = createdAt == null ? now.minusHours(2) : createdAt.minusMinutes(30);
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "apply_no", DemoSeedNumbers.applicationNo(seedIndex),
                "patient_id", patientId,
                "source_visit_id", null,
                "source_type", sourceType,
                "applicant_doctor_id", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "applicant_department_id", DemoSeedSqlSupport.DEMO_DEPT_ID,
                "target_department_id", DemoSeedSqlSupport.DEMO_DEPT_ID,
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
                "created_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "created_at", createdAt,
                "updated_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return support.upsertBySeedNumber("inpatient_application", "apply_no", "ZYSQ", 1000 + seedIndex, legacyApplyNo, values);
    }

    private long upsertEncounter(
            int seedIndex,
            String legacyInpatientNo,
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
        LocalDateTime createdAt = admissionTime == null ? now.minusHours(1) : admissionTime.minusMinutes(15);
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "inpatient_no", DemoSeedNumbers.inpatientNo(seedIndex),
                "application_id", applicationId,
                "patient_id", patientId,
                "source_visit_id", null,
                "admitting_department_id", DemoSeedSqlSupport.DEMO_DEPT_ID,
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
                "created_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "created_at", createdAt,
                "updated_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return support.upsertBySeedNumber("inpatient_encounter", "inpatient_no", "IP",
                DemoSeedNumbers.inpatientSequence(seedIndex), legacyInpatientNo, values);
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
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "ward_id", wardId,
                "room_id", roomId,
                "bed_no", bedNo,
                "bed_no_sort_key", com.carelink.inpatient.application.common.NaturalOrder.sortKey(bedNo),
                "bed_type", "STANDARD",
                "status", status,
                "is_added_bed", 0,
                "current_encounter_id", currentEncounterId,
                "cleaning_until", cleaningUntil,
                "remark", remark,
                "is_locked", locked,
                "lock_reason", lockReason,
                "archived_at", null,
                "created_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "created_at", now,
                "updated_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        return support.upsert("bed", "room_id = ? AND bed_no = ?", new Object[]{roomId, bedNo}, values);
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
        LocalDateTime now = DemoSeedSqlSupport.nowUtc();
        LocalDateTime reserved = startedAt == null ? reservedAt : startedAt.minusMinutes(30);
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "encounter_id", encounterId,
                "bed_id", bedId,
                "ward_id", wardId,
                "room_id", roomId,
                "assignment_type", assignmentType,
                "status", status,
                "reason", reason,
                "recommendation_id", null,
                "assigned_by", assignedBy,
                "reserved_at", reserved,
                "started_at", startedAt,
                "ended_at", endedAt,
                "ended_by", null,
                "approval_level", "HEAD_NURSE",
                "secondary_approved_by", null,
                "secondary_approved_at", null,
                "created_by", DemoSeedSqlSupport.DEMO_NURSE_ID,
                "created_at", reserved,
                "updated_by", DemoSeedSqlSupport.DEMO_NURSE_ID,
                "updated_at", now,
                "version", 0
        );
        support.upsert("bed_assignment",
                "encounter_id = ? AND bed_id = ? AND assignment_type = ?",
                new Object[]{encounterId, bedId, assignmentType}, values);
    }

    void seedDoctorAssignments(LocalDateTime now) {
        Long e1 = support.seedEncounterId(1, "IP-DEMO-001");
        Long e2 = support.seedEncounterId(2, "IP-DEMO-002");
        Long e3 = support.seedEncounterId(3, "IP-DEMO-003");
        // 主治分配不早于各患者入院（入院后 1 小时接诊）
        LocalDate today = DemoSeedSqlSupport.today();
        Map<Long, LocalDateTime> attendingSince = new LinkedHashMap<>();
        if (e1 != null) {
            attendingSince.put(e1, DemoSeedSqlSupport.shanghaiAt(today.minusDays(2), 10, 0));
        }
        if (e2 != null) {
            attendingSince.put(e2, DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 10, 0));
        }
        if (e3 != null) {
            attendingSince.put(e3, DemoSeedSqlSupport.shanghaiAt(today.minusDays(4), 12, 0));
        }
        attendingSince.forEach((encounterId, assignedAt) -> upsertDoctorAssignment(
                encounterId, DemoSeedSqlSupport.DEMO_DOCTOR_ID, "ATTENDING", "ACTIVE",
                null, "主治医师接诊", assignedAt, now));
        if (e1 != null) {
            // 会诊分配与会诊医嘱对齐：医嘱 now-6h 提交、now-5h 校对后分配，会诊 now-1h 结束
            upsertDoctorAssignment(e1, 3003L, "CONSULTANT", "ENDED",
                    now.minusHours(1), "心内科会诊已完成（历史展示）", now.minusHours(4), now);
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
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "encounter_id", encounterId,
                "doctor_id", doctorId,
                "role", role,
                "status", status,
                "source", "MANUAL",
                "recommendation_id", null,
                "workload_snapshot", null,
                "reason", reason,
                "assigned_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "assigned_at", assignedAt,
                "ended_at", endedAt,
                "created_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "created_at", assignedAt,
                "updated_by", DemoSeedSqlSupport.DEMO_ACTOR_ID,
                "updated_at", now,
                "version", 0
        );
        support.upsert("doctor_assignment",
                "encounter_id = ? AND doctor_id = ? AND role = ?",
                new Object[]{encounterId, doctorId, role}, values);
    }
}
