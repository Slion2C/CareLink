package com.carelink.inpatient.application.share;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T6A 模块 J 回归：归档版本披露红线（旧 ACTIVE + 新 SUPERSEDED 混合）、J-06 只读工作量查询。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenShareRegressionTest {

    private static final AtomicLong SEQ = new AtomicLong(810_000_000L);

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> recordIds = new ArrayList<>();
    private final List<Long> workloadIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();
    private final List<Long> roomIds = new ArrayList<>();
    private final List<Long> bedIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long bedId : bedIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE id = ?", bedId);
        }
        for (Long roomId : roomIds) {
            jdbcTemplate.update("DELETE FROM room WHERE id = ?", roomId);
        }
        for (Long roomTypeId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", roomTypeId);
        }
        for (Long recordId : recordIds) {
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id = ?", recordId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", recordId);
        }
        for (Long workloadId : workloadIds) {
            jdbcTemplate.update("DELETE FROM nurse_workload_daily WHERE id = ?", workloadId);
        }
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM critical_value_alert WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        recordIds.clear();
        encounterIds.clear();
        wardIds.clear();
        workloadIds.clear();
        roomTypeIds.clear();
        roomIds.clear();
        bedIds.clear();
    }

    @Test
    @DisplayName("J-01/J-05：草稿不外露，仅 SUPERSEDED 不暴露修订版本，混合 ACTIVE+SUPERSEDED 取最新 ACTIVE")
    void mixedArchiveVersionsExposeOnlyActiveVersion() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        long wardId = SEQ.incrementAndGet();
        long encounterId = SEQ.incrementAndGet();
        String wardCode = "WS" + tag;
        String inpatientNo = "IPJ" + tag;
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, wardId, wardCode, "共享回归病区" + tag);
        wardIds.add(wardId);
        jdbcTemplate.update("""
                INSERT INTO inpatient_encounter (id, inpatient_no, application_id, patient_id, admitting_department_id, ward_id, status, admission_type, severity, admission_time, created_at, updated_at, version)
                VALUES (?, ?, 1, 10001, 1001, ?, 'IN_HOSPITAL', 'ELECTIVE', 'STABLE', TIMESTAMP '2026-12-21 00:00:00', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, encounterId, inpatientNo, wardId);
        encounterIds.add(encounterId);

        long draftRecord = SEQ.incrementAndGet();
        long onlySupRecord = SEQ.incrementAndGet();
        long mixedRecord = SEQ.incrementAndGet();
        long draftVersion = SEQ.incrementAndGet();
        long supDraftRevision = SEQ.incrementAndGet();
        long onlySupVersion = SEQ.incrementAndGet();
        long oldActiveVersion = SEQ.incrementAndGet();
        long newSupersededVersion = SEQ.incrementAndGet();

        insertRecord(draftRecord, encounterId, "入院记录草稿", "DRAFT", "RESIDENT_DRAFT", draftVersion, 1);
        insertRecord(onlySupRecord, encounterId, "质控退回病历", "DRAFT", "RETURNED_QC", supDraftRevision, 2);
        insertRecord(mixedRecord, encounterId, "混合归档病历", "ARCHIVED", "SIGNED", newSupersededVersion, 3);

        // 只有 SUPERSEDED 归档：对外 currentVersionId 必须为 null，绝不暴露修订草稿版本
        insertArchive(SEQ.incrementAndGet(), "ARC-SUP-" + tag, onlySupRecord, onlySupVersion,
                "SUPERSEDED", "2026-12-20 10:00:00", 1);
        // 旧 ACTIVE + 新 SUPERSEDED 混合：仍取最新 ACTIVE 版本，并带质控修订提醒
        insertArchive(SEQ.incrementAndGet(), "ARC-ACT-" + tag, mixedRecord, oldActiveVersion,
                "ACTIVE", "2026-12-19 10:00:00", 0);
        insertArchive(SEQ.incrementAndGet(), "ARC-NEW-SUP-" + tag, mixedRecord, newSupersededVersion,
                "SUPERSEDED", "2026-12-21 10:00:00", 1);

        String emrScope = openToken("2003", RoleCode.ATTENDING, wardCode, Set.of("inpatient:read", "inpatient.emr:read"));

        MvcResult listRes = mockMvc.perform(get("/open/inpatient/v1/encounters/" + encounterId + "/emr-records")
                        .header("Authorization", emrScope))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode list = objectMapper.readTree(listRes.getResponse().getContentAsString()).path("data");
        assertThat(list.size()).isEqualTo(2);
        Map<String, JsonNode> byId = new HashMap<>();
        list.forEach(node -> byId.put(node.path("recordId").asText(), node));
        assertThat(byId).doesNotContainKey(Long.toString(draftRecord));
        JsonNode onlySup = byId.get(Long.toString(onlySupRecord));
        assertThat(onlySup).isNotNull();
        assertThat(onlySup.path("currentVersionId").isNull()).isTrue();
        assertThat(onlySup.path("qcRevisionNotice").asBoolean()).isTrue();
        JsonNode mixed = byId.get(Long.toString(mixedRecord));
        assertThat(mixed).isNotNull();
        assertThat(mixed.path("currentVersionId").asText()).isEqualTo(Long.toString(oldActiveVersion));
        assertThat(mixed.path("qcRevisionNotice").asBoolean()).isTrue();

        MvcResult summaryRes = mockMvc.perform(get("/open/inpatient/v1/inpatients/" + inpatientNo + "/summary")
                        .header("Authorization", emrScope))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode summary = objectMapper.readTree(summaryRes.getResponse().getContentAsString()).path("data");
        JsonNode summaryRecords = summary.path("emrRecords");
        assertThat(summaryRecords.size()).isEqualTo(2);
        Map<String, JsonNode> summaryById = new HashMap<>();
        summaryRecords.forEach(node -> summaryById.put(node.path("recordId").asText(), node));
        assertThat(summaryById).doesNotContainKey(Long.toString(draftRecord));
        assertThat(summaryById.get(Long.toString(onlySupRecord)).path("currentVersionId").isNull()).isTrue();
        assertThat(summaryById.get(Long.toString(mixedRecord)).path("currentVersionId").asText())
                .isEqualTo(Long.toString(oldActiveVersion));
        assertThat(summary.path("qcRevisionNotice").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("J-06：只读读取护士工作量日统计，不写库且返回已存行")
    void workloadQueryReadsWithoutMutating() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        long wardId = SEQ.incrementAndGet();
        String wardCode = "WW" + tag;
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, wardId, wardCode, "工作量回归病区" + tag);
        wardIds.add(wardId);
        long workloadId = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO nurse_workload_daily (id, ward_id, nurse_id, stat_date, shift_code, task_total, task_completed, task_skipped, task_pending, workload_points, generated_at, created_by, created_at, updated_at, version)
                VALUES (?, ?, 4011, DATE '2026-12-21', 'DAY', 5, 3, 1, 1, 4.50, TIMESTAMP '2026-12-21 08:00:00', 2010, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, workloadId, wardId);
        workloadIds.add(workloadId);

        String workloadScope = openToken("2010", RoleCode.HEAD_NURSE, wardCode, Set.of("inpatient.workload:read"));
        MvcResult result = mockMvc.perform(get("/open/inpatient/v1/wards/" + wardId + "/workload")
                        .param("date", "2026-12-21")
                        .param("shiftCode", "DAY")
                        .header("Authorization", workloadScope))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.size()).isEqualTo(1);
        assertThat(data.get(0).path("wardId").asText()).isEqualTo(Long.toString(wardId));
        assertThat(data.get(0).path("nurseId").asText()).isEqualTo("4011");
        assertThat(data.get(0).path("nurseName").asText()).isEqualTo("周丽娟");
        assertThat(data.get(0).path("taskTotal").asInt()).isEqualTo(5);
        assertThat(data.get(0).path("taskCompleted").asInt()).isEqualTo(3);
        assertThat(data.get(0).path("taskPending").asInt()).isEqualTo(1);

        Map<String, Object> stored = jdbcTemplate.queryForMap(
                "SELECT task_total, workload_points, version FROM nurse_workload_daily WHERE id = ?", workloadId);
        assertThat(((Number) stored.get("task_total")).intValue()).isEqualTo(5);
        assertThat(((Number) stored.get("version")).intValue()).isZero();
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM nurse_workload_daily WHERE ward_id = ?", Long.class, wardId);
        assertThat(count).isEqualTo(1L);
    }

    @Test
    @DisplayName("J-03：病区授权优先于 careLevel 校验，停用病区/停用病房的 AVAILABLE 床位不外露")
    void bedAvailabilityRespectsWardPriorityAndActiveArea() throws Exception {
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        long activeWardId = insertWard("WB" + tag, "ACTIVE");
        String activeWardCode = jdbcTemplate.queryForObject(
                "SELECT ward_code FROM ward WHERE id = ?", String.class, activeWardId);
        long inactiveWardId = insertWard("WD" + tag, "INACTIVE");
        String inactiveWardCode = jdbcTemplate.queryForObject(
                "SELECT ward_code FROM ward WHERE id = ?", String.class, inactiveWardId);
        long roomTypeId = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO room_type (id, type_code, type_name, bed_count, daily_fee, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, '双人间', 2, 120.00, 'ACTIVE', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, roomTypeId, "RTB" + tag);
        roomTypeIds.add(roomTypeId);
        long activeRoomId = insertRoom(activeWardId, roomTypeId, "B101", "ACTIVE");
        long inactiveRoomId = insertRoom(activeWardId, roomTypeId, "B102", "INACTIVE");
        long inactiveWardRoomId = insertRoom(inactiveWardId, roomTypeId, "D101", "ACTIVE");
        long activeBedId = insertBed(activeWardId, activeRoomId, "B101-01");
        insertBed(activeWardId, inactiveRoomId, "B102-01");
        insertBed(inactiveWardId, inactiveWardRoomId, "D101-01");

        String bedScope = openToken("2001", RoleCode.RESIDENT, activeWardCode, Set.of("inpatient.bed:read"));
        MvcResult activeRes = mockMvc.perform(get("/open/inpatient/v1/wards/" + activeWardId + "/bed-availability")
                        .header("Authorization", bedScope))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode activeData = objectMapper.readTree(activeRes.getResponse().getContentAsString()).path("data");
        assertThat(activeData.size()).isEqualTo(1);
        assertThat(activeData.get(0).path("bedId").asText()).isEqualTo(Long.toString(activeBedId));

        String inactiveWardScope = openToken("2001", RoleCode.RESIDENT, inactiveWardCode, Set.of("inpatient.bed:read"));
        mockMvc.perform(get("/open/inpatient/v1/wards/" + inactiveWardId + "/bed-availability")
                        .header("Authorization", inactiveWardScope))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", is(0)));

        // 跨病区 + 非法 careLevelId：病区权限 403 优先于护理级别参数错误
        String otherWardScope = openToken("2001", RoleCode.RESIDENT, "W_OTHER", Set.of("inpatient.bed:read"));
        mockMvc.perform(get("/open/inpatient/v1/wards/" + activeWardId + "/bed-availability")
                        .param("careLevelId", "bad-id")
                        .header("Authorization", otherWardScope))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 未知病区 + 非法 careLevelId：病区不存在 404 优先
        mockMvc.perform(get("/open/inpatient/v1/wards/999999999/bed-availability")
                        .param("careLevelId", "bad-id")
                        .header("Authorization", bedScope))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
    }

    private long insertWard(String wardCode, String status) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, ?, 1001, 'MIXED', 0, ?, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, wardCode, "床位回归病区" + wardCode, status);
        wardIds.add(id);
        return id;
    }

    private long insertRoom(long wardId, long roomTypeId, String roomNo, String status) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, floor_no, gender_restriction, isolation_level, status, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, '2F', 'MIXED', 'NONE', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, wardId, roomNo, roomTypeId, status);
        roomIds.add(id);
        return id;
    }

    private long insertBed(long wardId, long roomId, String bedNo) {
        long id = SEQ.incrementAndGet();
        jdbcTemplate.update("""
                INSERT INTO bed (id, ward_id, room_id, bed_no, bed_type, status, is_added_bed, is_locked, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, 'STANDARD', 'AVAILABLE', 0, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, wardId, roomId, bedNo);
        bedIds.add(id);
        return id;
    }

    private String openToken(String userId, RoleCode role, String wardCode, Set<String> scopes) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role),
                        Set.of(wardCode), "1001", "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private void insertRecord(
            long id,
            long encounterId,
            String title,
            String status,
            String reviewStage,
            Long currentVersionId,
            int recordSeq
    ) {
        jdbcTemplate.update("""
                INSERT INTO emr_record (id, record_no, encounter_id, patient_id, emr_category, record_type, title,
                    record_date, record_seq, template_id, template_version, author_doctor_id, department_id,
                    status, current_version_id, creation_source, review_stage, qc_status, version, created_at, updated_at)
                VALUES (?, ?, ?, 10001, 'INPATIENT', 'ADMISSION', ?, DATE '2026-12-21', ?, 0, 'CRITICAL_VALUE',
                    3003, 1001, ?, ?, 'MANUAL', ?, 'ON_TIME', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, id, "EMR" + id, encounterId, title, recordSeq, status, currentVersionId, reviewStage);
        recordIds.add(id);
    }

    private void insertArchive(
            long id,
            String archiveNo,
            long recordId,
            long versionId,
            String status,
            String archivedAt,
            int qcRevisionNotice
    ) {
        jdbcTemplate.update("""
                INSERT INTO emr_archive (id, archive_no, record_id, version_id, archive_type, content_hash,
                    archive_scope, status, archived_by, archived_at, qc_revision_notice, created_at, updated_at, version)
                VALUES (?, ?, ?, ?, 'PDF', ?, 'SINGLE', ?, 3003, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, id, archiveNo, recordId, versionId, "a".repeat(64), status,
                java.sql.Timestamp.valueOf(archivedAt), qcRevisionNotice);
    }
}
