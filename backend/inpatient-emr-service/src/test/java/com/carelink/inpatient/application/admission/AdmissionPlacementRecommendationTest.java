package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.stub.StubAiPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 1 Issue #20：申请级床位/医生推荐 → reserveBed 接收闭环（非 contract 测试）。
 * 覆盖推荐快照不占床、新接收路径同事务预留/指派/回滚、无床位临时加床选项、角色与超限加床门禁、
 * 取消释放预留床位与医生关系、AI 失败回退规则引擎。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdmissionPlacementRecommendationTest {

    private static final long ROOM_TYPE_ID = 96001L;
    private static final long WARD_1001 = 96001L;
    private static final long WARD_1002 = 96002L;
    private static final long WARD_TEMP_OK = 96003L;
    private static final long ROOM_1001 = 96001L;
    private static final long ROOM_1002 = 96002L;
    private static final long ROOM_TEMP_OK = 96003L;
    private static final long BED_NORMAL_1 = 96001L;
    private static final long BED_NORMAL_2 = 96002L;
    private static final long BED_TEMP_1 = 96003L;
    private static final long BED_OCCUPIED = 96004L;
    private static final long BED_TEMP_2 = 96020L;
    private static final long BED_TEMP_3 = 96021L;
    private static final long BED_1002_DISABLED = 96031L;
    private static final long BED_TEMP_UNDER_LIMIT = 96034L;

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private StubAiPort stubAiPort;

    @BeforeEach
    void fixtures() {
        cleanup();
        jdbcTemplate.update("""
                INSERT INTO room_type (id, type_code, type_name, bed_count, daily_fee, status, sort_no, version)
                VALUES (?, 'RT-T15P1', 'T15安置房型', 1, 100.00, 'ACTIVE', 0, 0)
                """, ROOM_TYPE_ID);
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, version)
                VALUES (?, 'W-T15P1', 'T15安置病区', 1001, 'MIXED', 0, 'ACTIVE', 0, 0)
                """, WARD_1001);
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, version)
                VALUES (?, 'W-T15P1-B', 'T15无床病区', 1002, 'MIXED', 0, 'ACTIVE', 0, 0)
                """, WARD_1002);
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, version)
                VALUES (?, ?, '701', ?, 'MIXED', 'NONE', 'ACTIVE', 0)
                """, ROOM_1001, WARD_1001, ROOM_TYPE_ID);
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, version)
                VALUES (?, ?, '702', ?, 'MIXED', 'NONE', 'ACTIVE', 0)
                """, ROOM_1002, WARD_1002, ROOM_TYPE_ID);
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, version)
                VALUES (?, 'W-T15P1-T', 'T15未超限加床病区', 1001, 'MIXED', 0, 'ACTIVE', 0, 0)
                """, WARD_TEMP_OK);
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, version)
                VALUES (?, ?, '703', ?, 'MIXED', 'NONE', 'ACTIVE', 0)
                """, ROOM_TEMP_OK, WARD_TEMP_OK, ROOM_TYPE_ID);
        insertBed(BED_NORMAL_1, WARD_1001, ROOM_1001, "701-01", "AVAILABLE", 0);
        insertBed(BED_NORMAL_2, WARD_1001, ROOM_1001, "701-02", "AVAILABLE", 0);
        insertBed(BED_TEMP_1, WARD_1001, ROOM_1001, "701-J1", "AVAILABLE", 1);
        insertBed(BED_OCCUPIED, WARD_1001, ROOM_1001, "701-03", "OCCUPIED", 0);
        insertBed(BED_TEMP_2, WARD_1001, ROOM_1001, "701-J2", "AVAILABLE", 1);
        insertBed(BED_TEMP_3, WARD_1001, ROOM_1001, "701-J3", "AVAILABLE", 1);
        insertBed(BED_1002_DISABLED, WARD_1002, ROOM_1002, "702-01", "DISABLED", 0);
        insertBed(BED_TEMP_UNDER_LIMIT, WARD_TEMP_OK, ROOM_TEMP_OK, "703-J1", "AVAILABLE", 1);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        reset(stubAiPort);
        List<Long> apps = jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T15-P1%'", Long.class);
        for (Long appId : apps) {
            List<Long> encounters = jdbcTemplate.queryForList(
                    "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, appId);
            for (Long encounterId : encounters) {
                jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
                jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            }
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE application_id = ?", appId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE application_id = ?", appId);
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        jdbcTemplate.update("DELETE FROM bed WHERE id BETWEEN 96001 AND 96040");
        jdbcTemplate.update("DELETE FROM room WHERE id BETWEEN 96001 AND 96010");
        jdbcTemplate.update("DELETE FROM ward WHERE id BETWEEN 96001 AND 96010");
        jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", ROOM_TYPE_ID);
    }

    @Test
    @DisplayName("申请级推荐返回床位/医生候选并写 application_id 快照，不占床、不写医生指派、不改申请状态")
    void placementRecommendationWritesSnapshotsWithoutOccupyingBedOrAssigningDoctor() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-rec-draft", "idem-t15p1-rec-sub", "2001", "1001", "1001", "10001");

        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-rec-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"specialtyCode\":\"心内\",\"preferCostEfficient\":true,\"includeWorkload\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.applicationId", is(Long.toString(appId))))
                .andExpect(jsonPath("$.data.bedRecommendationId", notNullValue()))
                .andExpect(jsonPath("$.data.doctorRecommendationId", notNullValue()))
                .andExpect(jsonPath("$.data.engine", is("RULE")))
                .andExpect(jsonPath("$.data.bedFull", is(false)))
                .andExpect(jsonPath("$.data.bedCandidates.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.doctorCandidates.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.expiresAt", notNullValue()))
                .andReturn();
        JsonNode data = objectMapper.readTree(recRes.getResponse().getContentAsString()).path("data");
        String bedRecId = data.path("bedRecommendationId").asText();
        String doctorRecId = data.path("doctorRecommendationId").asText();
        assertThat(data.path("doctorCandidates").findValuesAsText("doctorId")).contains("3003");

        // 三条推荐快照：床位 + 主治医生 + 本科室住院医师（独立快照，接收时分别采纳）
        List<java.util.Map<String, Object>> recs = jdbcTemplate.queryForList(
                "SELECT id, encounter_id, application_id, recommendation_type, status, expires_at FROM ai_recommendation WHERE application_id = ? ORDER BY recommendation_type",
                appId);
        assertThat(recs).hasSize(3);
        assertThat(recs).extracting(row -> row.get("recommendation_type"))
                .containsExactly("BED_ASSIGNMENT", "DOCTOR_ASSIGNMENT", "DOCTOR_ASSIGNMENT");
        assertThat(data.path("residentDoctorCandidates").findValuesAsText("doctorId")).contains("3001");
        assertThat(data.path("residentDoctorRecommendationId").asText()).isNotBlank()
                .isNotEqualTo(doctorRecId);
        for (var row : recs) {
            assertThat(row.get("encounter_id")).isNull();
            assertThat(row.get("status")).isEqualTo("GENERATED");
            assertThat(row.get("expires_at")).isNotNull();
        }
        assertThat(bedRecId).isNotBlank();
        assertThat(doctorRecId).isNotBlank();

        // 推荐不占床、不写分配、不改申请状态
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1))
                .isEqualTo("AVAILABLE");
        assertThat(jdbcTemplate.queryForObject("SELECT current_encounter_id FROM bed WHERE id = ?", Long.class, BED_NORMAL_1))
                .isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM bed_assignment WHERE recommendation_id = ?", Integer.class, Long.parseLong(bedRecId)))
                .isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM doctor_assignment WHERE recommendation_id = ?", Integer.class, Long.parseLong(doctorRecId)))
                .isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM inpatient_application WHERE id = ?", String.class, appId))
                .isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();

        // 非 SUBMITTED 申请拒绝生成推荐
        String doctor = token("2001", RoleCode.RESIDENT, "1001");
        MvcResult draftRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t15p1-draft-only")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"10001","sourceType":"INTERNAL","targetDepartmentId":"1001",
                                 "applicantDepartmentId":"1001","admissionReason":"T15-P1 draft only"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String draftId = objectMapper.readTree(draftRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + draftId + "/placement-recommendations")
                        .header("Authorization", headNurse)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("reserveBed=true 接收：同事务创建 PRE_ADMISSION、预留床位、指派医生、回填字段并接受两条推荐")
    void reserveBedAcceptCreatesEncounterReservesBedAssignsDoctorAndAcceptsRecommendations() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-acc-draft", "idem-t15p1-acc-sub", "2001", "1001", "1001", "10001");
        JsonNode rec = objectMapper.readTree(mockMvc.perform(
                        post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                                .header("Authorization", headNurse)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"specialtyCode\":\"心内\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");
        String bedRecId = rec.path("bedRecommendationId").asText();
        String doctorRecId = rec.path("doctorRecommendationId").asText();
        long targetBedId = Long.parseLong(rec.path("bedCandidates").get(0).path("bedId").asText());
        assertThat(targetBedId).isEqualTo(BED_NORMAL_1);

        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-acc-new")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reserveBed": true,
                                  "preferredBedId": "%d",
                                  "attendingDoctorId": "3003",
                                  "bedRecommendationId": "%s",
                                  "doctorRecommendationId": "%s",
                                  "triageNote": "按推荐收治"
                                }
                                """.formatted(targetBedId, bedRecId, doctorRecId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.status", is("ACCEPTED")))
                .andExpect(jsonPath("$.data.encounterStatus", is("PRE_ADMISSION")))
                .andExpect(jsonPath("$.data.wardId", is(Long.toString(WARD_1001))))
                .andExpect(jsonPath("$.data.roomId", is(Long.toString(ROOM_1001))))
                .andExpect(jsonPath("$.data.bedId", is(Long.toString(targetBedId))))
                .andExpect(jsonPath("$.data.bedAssignmentId", notNullValue()))
                .andExpect(jsonPath("$.data.attendingDoctorId", is("3003")))
                .andExpect(jsonPath("$.data.doctorAssignmentId", notNullValue()))
                .andReturn();
        JsonNode data = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        long encounterId = Long.parseLong(data.path("encounterId").asText());
        long bedAssignmentId = Long.parseLong(data.path("bedAssignmentId").asText());
        long doctorAssignmentId = Long.parseLong(data.path("doctorAssignmentId").asText());
        assertThat(data.path("inpatientNo").asText()).startsWith("IP");

        var encounter = jdbcTemplate.queryForMap(
                "SELECT application_id, status, ward_id, room_id, bed_id, attending_doctor_id FROM inpatient_encounter WHERE id = ?",
                encounterId);
        assertThat(encounter.get("application_id")).isEqualTo(appId);
        assertThat(encounter.get("status")).isEqualTo("PRE_ADMISSION");
        assertThat(encounter.get("ward_id")).isEqualTo(WARD_1001);
        assertThat(encounter.get("room_id")).isEqualTo(ROOM_1001);
        assertThat(encounter.get("bed_id")).isEqualTo(targetBedId);
        assertThat(encounter.get("attending_doctor_id")).isEqualTo(3003L);

        var bed = jdbcTemplate.queryForMap("SELECT status, current_encounter_id FROM bed WHERE id = ?", targetBedId);
        assertThat(bed.get("status")).isEqualTo("RESERVED");
        assertThat(bed.get("current_encounter_id")).isEqualTo(encounterId);

        var bedAssign = jdbcTemplate.queryForMap(
                "SELECT encounter_id, bed_id, status, assignment_type, recommendation_id, approval_level FROM bed_assignment WHERE id = ?",
                bedAssignmentId);
        assertThat(bedAssign.get("encounter_id")).isEqualTo(encounterId);
        assertThat(bedAssign.get("bed_id")).isEqualTo(targetBedId);
        assertThat(bedAssign.get("status")).isEqualTo("RESERVED");
        assertThat(bedAssign.get("assignment_type")).isEqualTo("ADMISSION");
        assertThat(bedAssign.get("recommendation_id")).isEqualTo(Long.parseLong(bedRecId));

        var docAssign = jdbcTemplate.queryForMap(
                "SELECT encounter_id, doctor_id, role, status, source, recommendation_id, workload_snapshot FROM doctor_assignment WHERE id = ?",
                doctorAssignmentId);
        assertThat(docAssign.get("encounter_id")).isEqualTo(encounterId);
        assertThat(docAssign.get("doctor_id")).isEqualTo(3003L);
        assertThat(docAssign.get("role")).isEqualTo("ATTENDING");
        assertThat(docAssign.get("status")).isEqualTo("ACTIVE");
        assertThat(docAssign.get("source")).isEqualTo("AI_SUGGESTED");
        assertThat(docAssign.get("recommendation_id")).isEqualTo(Long.parseLong(doctorRecId));
        assertThat(docAssign.get("workload_snapshot")).isNotNull();

        var bedRec = jdbcTemplate.queryForMap(
                "SELECT status, accepted_result_id FROM ai_recommendation WHERE id = ?", Long.parseLong(bedRecId));
        assertThat(bedRec.get("status")).isEqualTo("ACCEPTED");
        assertThat(bedRec.get("accepted_result_id")).isEqualTo(bedAssignmentId);
        var docRec = jdbcTemplate.queryForMap(
                "SELECT status, accepted_result_id FROM ai_recommendation WHERE id = ?", Long.parseLong(doctorRecId));
        assertThat(docRec.get("status")).isEqualTo("ACCEPTED");
        assertThat(docRec.get("accepted_result_id")).isEqualTo(doctorAssignmentId);

        var app = jdbcTemplate.queryForMap(
                "SELECT status, current_encounter_id FROM inpatient_application WHERE id = ?", appId);
        assertThat(app.get("status")).isEqualTo("ACCEPTED");
        assertThat(app.get("current_encounter_id")).isEqualTo(encounterId);
    }

    @Test
    @DisplayName("无可用床位推荐返回 bedFull=true 与 temporaryBedOptions")
    void bedFullPlacementReturnsTemporaryBedOptions() throws Exception {
        String doctor1002 = token("2002", RoleCode.RESIDENT, "1002");
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-full-draft", "idem-t15p1-full-sub", "2002", "1002", "1002", "10002");

        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", headNurse)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"includeWorkload\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bedFull", is(true)))
                .andExpect(jsonPath("$.data.bedCandidates.length()").value(0))
                .andExpect(jsonPath("$.data.temporaryBedOptions.allowed", is(true)))
                .andExpect(jsonPath("$.data.temporaryBedOptions.overLimitRequiresChief", is(false)))
                .andExpect(jsonPath("$.data.doctorRecommendationId", notNullValue()))
                .andReturn();
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("doctorCandidates").findValuesAsText("doctorId")).contains("3002");
        // 推荐仍只落快照，不写医生分配
        String docRecId = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("doctorRecommendationId").asText();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE recommendation_id = ?", Integer.class, Long.parseLong(docRecId)))
                .isZero();
        assertThat(doctor1002).isNotBlank();
    }

    @Test
    @DisplayName("选已占用床位或非法医生 accept 返回 409/403 并整笔回滚：申请仍 SUBMITTED、无 encounter/assignment")
    void invalidBedOrDoctorAcceptRollsBackEntirely() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-rb-draft", "idem-t15p1-rb-sub", "2001", "1001", "1001", "10001");

        // 已占用床位 -> 409 / 50005，整笔回滚
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-rb-occupied")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003"}
                                """.formatted(BED_OCCUPIED)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(statusOfApp(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_OCCUPIED))
                .isEqualTo("OCCUPIED");

        // 跨科室无效医生 3002 -> 403 / 50003；此前已创建 encounter/预留空间须整笔回滚
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-rb-baddoc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3002"}
                                """.formatted(BED_NORMAL_1)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        assertThat(statusOfApp(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1))
                .isEqualTo("AVAILABLE");
        assertThat(jdbcTemplate.queryForObject("SELECT current_encounter_id FROM bed WHERE id = ?", Long.class, BED_NORMAL_1))
                .isNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id IN (SELECT id FROM inpatient_encounter WHERE application_id = ?)",
                Integer.class, appId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id IN (SELECT id FROM inpatient_encounter WHERE application_id = ?)",
                Integer.class, appId)).isZero();

        // 不属于当前申请的他申请推荐：整笔回滚
        long otherAppId = submitted("idem-t15p1-rb2-draft", "idem-t15p1-rb2-sub", "2001", "1001", "1001", "10001");
        String otherBedRec = objectMapper.readTree(mockMvc.perform(
                        post("/api/inpatient/v1/admission-applications/" + otherAppId + "/placement-recommendations")
                                .header("Authorization", headNurse)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data").path("bedRecommendationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-rb-foreignrec")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "bedRecommendationId": "%s"}
                                """.formatted(BED_NORMAL_1, otherBedRec)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(statusOfApp(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1))
                .isEqualTo("AVAILABLE");
    }

    @Test
    @DisplayName("普通护士/医生 accept 403；超限临时加床非 CHIEF 拒绝且整笔回滚；仅指派医生不选床也可接收")
    void roleGatesOverflowTempBedAndDoctorOnlyAccept() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        String nurse = token("2011", RoleCode.NURSE, "1001");
        String doctor = token("2001", RoleCode.RESIDENT, "1001");
        long appId = submitted("idem-t15p1-role-draft", "idem-t15p1-role-sub", "2001", "1001", "1001", "10001");

        // 普通护士/医生 accept（含新字段）仍 403
        for (String caller : List.of(nurse, doctor)) {
            mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                            .header("Authorization", caller)
                            .header("Idempotency-Key", "idem-t15p1-role-forbid-" + caller.hashCode())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003"}
                                    """.formatted(BED_NORMAL_1)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }

        // 超限临时加床（病区已有 3 张加床 > 上限 2）：HEAD_NURSE 非 CHIEF -> 403，回滚
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-overflow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003"}
                                """.formatted(BED_TEMP_1)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        assertThat(statusOfApp(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_TEMP_1))
                .isEqualTo("AVAILABLE");

        // 只传 attendingDoctorId 不选床：可只指派医生，按旧语义创建 PRE_ADMISSION 且不锁床
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-doc-only")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attendingDoctorId\":\"3003\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("WAIT_BED")))
                .andExpect(jsonPath("$.data.encounterStatus", is("PRE_ADMISSION")))
                .andExpect(jsonPath("$.data.attendingDoctorId", is("3003")))
                .andExpect(jsonPath("$.data.doctorAssignmentId", notNullValue()))
                .andExpect(jsonPath("$.data.bedId").doesNotExist())
                .andReturn();
        JsonNode data = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        long encounterId = Long.parseLong(data.path("encounterId").asText());
        assertThat(jdbcTemplate.queryForObject("SELECT bed_id FROM inpatient_encounter WHERE id = ?", Long.class, encounterId))
                .isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT attending_doctor_id FROM inpatient_encounter WHERE id = ?", Long.class, encounterId))
                .isEqualTo(3003L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM doctor_assignment WHERE encounter_id = ? AND doctor_id = 3003", String.class, encounterId))
                .isEqualTo("ACTIVE");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1))
                .isEqualTo("AVAILABLE");
    }

    @Test
    @DisplayName("取消已接收的 PRE_ADMISSION 申请：床位释放 AVAILABLE、bed_assignment RELEASED、doctor_assignment ENDED")
    void cancelAcceptedPreAdmissionReleasesReservedBedAndEndsDoctorAssignment() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-can-draft", "idem-t15p1-can-sub", "2001", "1001", "1001", "10001");
        JsonNode rec = objectMapper.readTree(mockMvc.perform(
                        post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                                .header("Authorization", headNurse)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");
        String bedRecId = rec.path("bedRecommendationId").asText();
        String doctorRecId = rec.path("doctorRecommendationId").asText();

        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-can-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003",
                                 "bedRecommendationId": "%s", "doctorRecommendationId": "%s"}
                                """.formatted(BED_NORMAL_1, bedRecId, doctorRecId)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode acceptedData = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        long encounterId = Long.parseLong(acceptedData.path("encounterId").asText());
        long bedAssignmentId = Long.parseLong(acceptedData.path("bedAssignmentId").asText());
        long doctorAssignmentId = Long.parseLong(acceptedData.path("doctorAssignmentId").asText());
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_application WHERE id = ?", Integer.class, appId);

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/cancel")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-can-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者临时放弃住院，释放预留\",\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")));

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM inpatient_application WHERE id = ?", String.class, appId))
                .isEqualTo("CANCELLED");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM inpatient_encounter WHERE id = ?", String.class, encounterId))
                .isEqualTo("CANCELLED");
        var bed = jdbcTemplate.queryForMap("SELECT status, current_encounter_id FROM bed WHERE id = ?", BED_NORMAL_1);
        assertThat(bed.get("status")).isEqualTo("AVAILABLE");
        assertThat(bed.get("current_encounter_id")).isNull();
        var bedAssign = jdbcTemplate.queryForMap(
                "SELECT status, ended_at FROM bed_assignment WHERE id = ?", bedAssignmentId);
        assertThat(bedAssign.get("status")).isEqualTo("RELEASED");
        assertThat(bedAssign.get("ended_at")).isNotNull();
        var docAssign = jdbcTemplate.queryForMap(
                "SELECT status, ended_at FROM doctor_assignment WHERE id = ?", doctorAssignmentId);
        assertThat(docAssign.get("status")).isEqualTo("ENDED");
        assertThat(docAssign.get("ended_at")).isNotNull();
    }

    @Test
    @DisplayName("AI 重排失败时申请级医生推荐降级为 RULE 并仍返回规则候选")
    void aiFailureFallsBackToRuleDoctorCandidates() throws Exception {
        doThrow(new IllegalStateException("ai down")).when(stubAiPort).structured(any());
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-ai-draft", "idem-t15p1-ai-sub", "2001", "1001", "1001", "10001");

        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", headNurse)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"specialtyCode\":\"心内\",\"includeWorkload\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine", is("RULE")))
                .andExpect(jsonPath("$.data.doctorRecommendationId", notNullValue()))
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.path("doctorCandidates").findValuesAsText("doctorId")).contains("3003", "3004");
        String doctorRecId = data.path("doctorRecommendationId").asText();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT engine FROM ai_recommendation WHERE id = ?", String.class, Long.parseLong(doctorRecId)))
                .isEqualTo("RULE");
        verify(stubAiPort).structured(any());
    }

    @Test
    @DisplayName("CHIEF 可接收超限临时加床：bed_assignment 审批 SECONDARY_REVIEW 且 secondary_approved_by=CHIEF")
    void chiefAcceptsOverflowTemporaryBedWithSecondaryApproval() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        String chief = token("2004", RoleCode.CHIEF, "1001");
        long appId = submitted("idem-t15p1-chief-draft", "idem-t15p1-chief-sub", "2001", "1001", "1001", "10001");
        JsonNode rec = objectMapper.readTree(mockMvc.perform(
                        post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                                .header("Authorization", headNurse)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"specialtyCode\":\"心内\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");
        String bedRecId = rec.path("bedRecommendationId").asText();
        String doctorRecId = rec.path("doctorRecommendationId").asText();

        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", chief)
                        .header("Idempotency-Key", "idem-t15p1-chief-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reserveBed": true,
                                  "preferredBedId": "%d",
                                  "attendingDoctorId": "3003",
                                  "bedRecommendationId": "%s",
                                  "doctorRecommendationId": "%s"
                                }
                                """.formatted(BED_TEMP_1, bedRecId, doctorRecId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACCEPTED")))
                .andExpect(jsonPath("$.data.encounterStatus", is("PRE_ADMISSION")))
                .andExpect(jsonPath("$.data.bedId", is(Long.toString(BED_TEMP_1))))
                .andExpect(jsonPath("$.data.bedAssignmentId", notNullValue()))
                .andExpect(jsonPath("$.data.attendingDoctorId", is("3003")))
                .andExpect(jsonPath("$.data.doctorAssignmentId", notNullValue()))
                .andReturn();
        JsonNode data = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        long encounterId = Long.parseLong(data.path("encounterId").asText());
        long bedAssignmentId = Long.parseLong(data.path("bedAssignmentId").asText());
        long doctorAssignmentId = Long.parseLong(data.path("doctorAssignmentId").asText());

        var bedAssign = jdbcTemplate.queryForMap(
                "SELECT status, approval_level, secondary_approved_by, secondary_approved_at, recommendation_id FROM bed_assignment WHERE id = ?",
                bedAssignmentId);
        assertThat(bedAssign.get("status")).isEqualTo("RESERVED");
        assertThat(bedAssign.get("approval_level")).isEqualTo("SECONDARY_REVIEW");
        assertThat(bedAssign.get("secondary_approved_by")).isEqualTo(2004L);
        assertThat(bedAssign.get("secondary_approved_at")).isNotNull();
        assertThat(bedAssign.get("recommendation_id")).isEqualTo(Long.parseLong(bedRecId));

        var encounter = jdbcTemplate.queryForMap(
                "SELECT status, ward_id, room_id, bed_id, attending_doctor_id FROM inpatient_encounter WHERE id = ?", encounterId);
        assertThat(encounter.get("status")).isEqualTo("PRE_ADMISSION");
        assertThat(encounter.get("ward_id")).isEqualTo(WARD_1001);
        assertThat(encounter.get("room_id")).isEqualTo(ROOM_1001);
        assertThat(encounter.get("bed_id")).isEqualTo(BED_TEMP_1);
        assertThat(encounter.get("attending_doctor_id")).isEqualTo(3003L);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_TEMP_1))
                .isEqualTo("RESERVED");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ai_recommendation WHERE id = ?", String.class, Long.parseLong(bedRecId)))
                .isEqualTo("ACCEPTED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM ai_recommendation WHERE id = ?", String.class, Long.parseLong(doctorRecId)))
                .isEqualTo("ACCEPTED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM doctor_assignment WHERE id = ?", String.class, doctorAssignmentId))
                .isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("HEAD_NURSE 在临时加床未超限时可使用临时床正常接收（approval_level=HEAD_NURSE）")
    void headNurseAcceptsTemporaryBedWithinLimitSuccessfully() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-tempok-draft", "idem-t15p1-tempok-sub", "2001", "1001", "1001", "10001");

        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-tempok-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003"}
                                """.formatted(BED_TEMP_UNDER_LIMIT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACCEPTED")))
                .andExpect(jsonPath("$.data.bedId", is(Long.toString(BED_TEMP_UNDER_LIMIT))))
                .andReturn();
        JsonNode data = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        long encounterId = Long.parseLong(data.path("encounterId").asText());
        long bedAssignmentId = Long.parseLong(data.path("bedAssignmentId").asText());

        var bedAssign = jdbcTemplate.queryForMap(
                "SELECT status, approval_level, secondary_approved_by FROM bed_assignment WHERE id = ?", bedAssignmentId);
        assertThat(bedAssign.get("status")).isEqualTo("RESERVED");
        assertThat(bedAssign.get("approval_level")).isEqualTo("HEAD_NURSE");
        assertThat(bedAssign.get("secondary_approved_by")).isNull();
        var encounter = jdbcTemplate.queryForMap(
                "SELECT ward_id, room_id, bed_id, attending_doctor_id FROM inpatient_encounter WHERE id = ?", encounterId);
        assertThat(encounter.get("ward_id")).isEqualTo(WARD_TEMP_OK);
        assertThat(encounter.get("room_id")).isEqualTo(ROOM_TEMP_OK);
        assertThat(encounter.get("bed_id")).isEqualTo(BED_TEMP_UNDER_LIMIT);
        assertThat(encounter.get("attending_doctor_id")).isEqualTo(3003L);
    }

    @Test
    @DisplayName("幂等重放：推荐接口与 accept 同 Idempotency-Key 返回一致结果，不重复写推荐/分配")
    void idempotentReplayForPlacementRecommendationAndAccept() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-idem-draft", "idem-t15p1-idem-sub", "2001", "1001", "1001", "10001");
        String recBody = "{\"specialtyCode\":\"心内\"}";
        MvcResult rec1 = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-idem-rec")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(recBody))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult rec2 = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-idem-rec")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(recBody))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode recData = objectMapper.readTree(rec1.getResponse().getContentAsString()).path("data");
        assertThat(objectMapper.readTree(rec2.getResponse().getContentAsString()).path("data")).isEqualTo(recData);
        // 床位 + 主治 + 住院医师三条快照，幂等重放不重复写
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_recommendation WHERE application_id = ?", Integer.class, appId)).isEqualTo(3);

        String bedRecId = recData.path("bedRecommendationId").asText();
        String doctorRecId = recData.path("doctorRecommendationId").asText();
        String acceptBody = """
                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003",
                 "bedRecommendationId": "%s", "doctorRecommendationId": "%s"}
                """.formatted(BED_NORMAL_1, bedRecId, doctorRecId);
        MvcResult acc1 = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-idem-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(acceptBody))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult acc2 = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-idem-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(acceptBody))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode accData = objectMapper.readTree(acc1.getResponse().getContentAsString()).path("data");
        assertThat(objectMapper.readTree(acc2.getResponse().getContentAsString()).path("data")).isEqualTo(accData);
        long encounterId = Long.parseLong(accData.path("encounterId").asText());
        assertThat(encounterCount(appId)).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ?", Integer.class, encounterId)).isEqualTo(1);
        // 主治 + 默认本科室住院医师两条分配，幂等重放不重复写
        assertThat(accData.path("residentDoctorId").asText()).isEqualTo("3001");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ?", Integer.class, encounterId)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_recommendation WHERE application_id = ? AND status = 'ACCEPTED'",
                Integer.class, appId)).isEqualTo(2);
        // 床位 + 主治 + 住院医师三条快照，幂等重放不重复写
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_recommendation WHERE application_id = ?", Integer.class, appId)).isEqualTo(3);
    }

    @Test
    @DisplayName("并发占床：两申请同时 accept 同一可用床，一个成功一个 409 且失败方完整回滚")
    void concurrentAcceptsForSameBedOneSucceedsOneConflictsAndRollsBack() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appA = submitted("idem-t15p1-conc-a-draft", "idem-t15p1-conc-a-sub", "2001", "1001", "1001", "10001");
        long appB = submitted("idem-t15p1-conc-b-draft", "idem-t15p1-conc-b-sub", "2001", "1001", "1001", "10002");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> left = pool.submit(() -> raceAccept(
                    headNurse, appA, "idem-t15p1-conc-a", BED_NORMAL_1, ready, start));
            Future<MvcResult> right = pool.submit(() -> raceAccept(
                    headNurse, appB, "idem-t15p1-conc-b", BED_NORMAL_1, ready, start));
            ready.await();
            start.countDown();
            MvcResult leftRes = left.get();
            MvcResult rightRes = right.get();
            List<Integer> statuses = List.of(leftRes.getResponse().getStatus(), rightRes.getResponse().getStatus());
            assertThat(statuses.stream().filter(code -> code == 200).count()).isEqualTo(1);
            assertThat(statuses.stream().filter(code -> code == 409).count()).isEqualTo(1);
            MvcResult failed = leftRes.getResponse().getStatus() == 409 ? leftRes : rightRes;
            long failedApp = leftRes.getResponse().getStatus() == 409 ? appA : appB;
            long wonApp = failedApp == appA ? appB : appA;
            int code = objectMapper.readTree(failed.getResponse().getContentAsString()).path("code").asInt();
            assertThat(code).isIn(ErrorCode.BED_CONFLICT.getCode(), ErrorCode.STATE_CONFLICT.getCode());
            assertThat(statusOfApp(failedApp)).isEqualTo("SUBMITTED");
            assertThat(statusOfApp(wonApp)).isEqualTo("ACCEPTED");
            assertThat(encounterCount(failedApp)).isZero();
            assertThat(encounterCount(wonApp)).isEqualTo(1L);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1)).isEqualTo("RESERVED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bed_assignment WHERE bed_id = ? AND status = 'RESERVED'",
                    Integer.class, BED_NORMAL_1)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id IN (SELECT id FROM inpatient_encounter WHERE application_id = ?)",
                    Integer.class, failedApp)).isZero();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id IN (SELECT id FROM inpatient_encounter WHERE application_id = ?)",
                    Integer.class, failedApp)).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    private MvcResult raceAccept(
            String token,
            long appId,
            String key,
            long bedId,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {
        ready.countDown();
        start.await();
        return mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", token)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003"}
                                """.formatted(bedId)))
                .andReturn();
    }

    @Test
    @DisplayName("推荐过期：床位推荐/医生推荐 expires_at 置过去后 accept 返回 409 并整笔回滚")
    void expiredRecommendationReturnsConflictAndRollsBack() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-exp-draft", "idem-t15p1-exp-sub", "2001", "1001", "1001", "10001");
        JsonNode rec = objectMapper.readTree(mockMvc.perform(
                        post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                                .header("Authorization", headNurse)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");
        String bedRecId = rec.path("bedRecommendationId").asText();
        String doctorRecId = rec.path("doctorRecommendationId").asText();

        jdbcTemplate.update(
                "UPDATE ai_recommendation SET expires_at = DATEADD('MINUTE', -5, CURRENT_TIMESTAMP) WHERE id = ?",
                Long.parseLong(bedRecId));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-exp-bed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "bedRecommendationId": "%s"}
                                """.formatted(BED_NORMAL_1, bedRecId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(statusOfApp(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1))
                .isEqualTo("AVAILABLE");

        // 医生推荐过期单独用例
        long docExpApp = submitted("idem-t15p1-expdoc-draft", "idem-t15p1-expdoc-sub", "2001", "1001", "1001", "10001");
        JsonNode rec2 = objectMapper.readTree(mockMvc.perform(
                        post("/api/inpatient/v1/admission-applications/" + docExpApp + "/placement-recommendations")
                                .header("Authorization", headNurse)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");
        String expiredDocRec = rec2.path("doctorRecommendationId").asText();
        jdbcTemplate.update(
                "UPDATE ai_recommendation SET expires_at = DATEADD('MINUTE', -5, CURRENT_TIMESTAMP) WHERE id = ?",
                Long.parseLong(expiredDocRec));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + docExpApp + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t15p1-exp-doc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reserveBed": true, "preferredBedId": "%d", "attendingDoctorId": "3003",
                                 "doctorRecommendationId": "%s"}
                                """.formatted(BED_NORMAL_1, expiredDocRec)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(statusOfApp(docExpApp)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(docExpApp)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1))
                .isEqualTo("AVAILABLE");
    }

    @Test
    @DisplayName("推荐接口权限：HEAD_NURSE/CHIEF 允许，普通护士/住院医/医生 403，申请不存在 404")
    void placementRecommendationPermissionsAndNotFound() throws Exception {
        long appId = submitted("idem-t15p1-perm-draft", "idem-t15p1-perm-sub", "2001", "1001", "1001", "10001");
        String nurse = token("2011", RoleCode.NURSE, "1001");
        String resident = token("2001", RoleCode.RESIDENT, "1001");
        String doctor = token("2001", RoleCode.DOCTOR, "1001");
        String chief = token("2004", RoleCode.CHIEF, "1001");
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");

        for (String caller : List.of(nurse, resident, doctor)) {
            mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                            .header("Authorization", caller)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", chief)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bedRecommendationId", notNullValue()));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/987654321098765432/placement-recommendations")
                        .header("Authorization", headNurse)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
    }

    @Test
    @DisplayName("无可用床位且病区临时加床已达上限时 temporaryBedOptions.overLimitRequiresChief=true")
    void temporaryBedOptionsOverLimitRequiresChiefBranch() throws Exception {
        insertBed(96032L, WARD_1002, ROOM_1002, "702-J1", "CLEANING", 1);
        insertBed(96033L, WARD_1002, ROOM_1002, "702-J2", "CLEANING", 1);
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-overopt-draft", "idem-t15p1-overopt-sub", "2002", "1002", "1002", "10002");

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", headNurse)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bedFull", is(true)))
                .andExpect(jsonPath("$.data.temporaryBedOptions.allowed", is(true)))
                .andExpect(jsonPath("$.data.temporaryBedOptions.overLimitRequiresChief", is(true)));
    }

    @Test
    @DisplayName("参数组合一致性校验：缺床位/无 reserveBed 的推荐/无医生的医生推荐返回 400 且无副作用")
    void invalidAcceptParameterCombinationsAreRejected() throws Exception {
        String headNurse = token("2010", RoleCode.HEAD_NURSE, "1001");
        long appId = submitted("idem-t15p1-combo-draft", "idem-t15p1-combo-sub", "2001", "1001", "1001", "10001");
        List<String> invalidBodies = List.of(
                "{\"reserveBed\":true,\"attendingDoctorId\":\"3003\"}",
                "{\"preferredBedId\":\"96001\",\"bedRecommendationId\":\"123\"}",
                "{\"reserveBed\":true,\"preferredBedId\":\"96001\",\"doctorRecommendationId\":\"123\"}"
        );
        int index = 0;
        for (String body : invalidBodies) {
            mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                            .header("Authorization", headNurse)
                            .header("Idempotency-Key", "idem-t15p1-combo-" + index++)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        }
        assertThat(statusOfApp(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, BED_NORMAL_1))
                .isEqualTo("AVAILABLE");
    }

    private void insertBed(long id, long wardId, long roomId, String bedNo, String status, int added) {
        jdbcTemplate.update("""
                INSERT INTO bed (id, ward_id, room_id, bed_no, bed_type, status, is_added_bed, is_locked, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0)
                """, id, wardId, roomId, bedNo, added == 1 ? "TEMPORARY" : "STANDARD", status, added);
    }

    private long submitted(String key, String submitKey, String doctorUserId, String applicantDept,
                           String targetDept, String patientId) throws Exception {
        String doctorToken = token(doctorUserId, RoleCode.RESIDENT, applicantDept);
        String body = """
                {
                  "patientId": "%s",
                  "sourceType": "INTERNAL",
                  "targetDepartmentId": "%s",
                  "applicantDepartmentId": "%s",
                  "preliminaryDiagnosisCode": "J18.9",
                  "preliminaryDiagnosisName": "社区获得性肺炎",
                  "admissionReason": "T15-P1 安置推荐与接收闭环",
                  "severity": "STABLE"
                }
                """.formatted(patientId, targetDept, applicantDept);
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        long appId = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", submitKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        return appId;
    }

    private String token(String userId, RoleCode role, String departmentId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), departmentId, "JWT"),
                Duration.ofMinutes(30));
    }

    private String statusOfApp(long appId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_application WHERE id = ?", String.class, appId);
    }

    private Long encounterCount(long appId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_encounter WHERE application_id = ?", Long.class, appId);
    }
}
