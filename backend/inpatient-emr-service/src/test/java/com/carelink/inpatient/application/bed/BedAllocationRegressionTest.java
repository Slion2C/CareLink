package com.carelink.inpatient.application.bed;

import com.carelink.inpatient.application.bed.BedModels.BedAssignmentRequest;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubAiPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T2B 回归：在院转床与写事务回滚、加床上限并发、AI 失败降级。不进入 contract 包。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BedAllocationRegressionTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private BedRepository bedRepository;
    @Autowired private RoomMapper roomMapper;
    @Autowired private WardRepository wardRepository;
    @Autowired private RoomTypeMapper roomTypeMapper;
    @Autowired private CareLevelMapper careLevelMapper;
    @Autowired private InpatientEncounterRepository encounterRepository;
    @Autowired private InpatientApplicationMapper applicationMapper;
    @Autowired private BedAssignmentMapper assignmentMapper;
    @Autowired private AiRecommendationMapper recommendationMapper;
    @Autowired private PatientPort patientPort;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private BedProperties bedProperties;
    @SpyBean private StubAiPort stubAiPort;

    private final List<Long> appIds = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        reset(stubAiPort);
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long appId : appIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long roomTypeId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", roomTypeId);
        }
        encounterIds.clear();
        appIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
    }

    @Test
    @DisplayName("在院 TRANSFER 原子释放原床为清洁中并占用新床；写事务失败回滚后原服务仍可分床")
    void inHospitalTransferIsAtomicAndFailedWriteRollsBack() throws Exception {
        String tag = tag();
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long wardId = createWard(admin, tag, false, List.of("801-01", "801-02"));
        long roomId = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '801'", Long.class, wardId);
        long firstBed = bedId(wardId, "801-01");
        long secondBed = bedId(wardId, "801-02");
        long encounterId = createEncounter(doctor, nurse, "10001", tag, true);

        MvcResult first = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-xfer-a-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"ADMISSION","reason":"在院首次占床"}
                                """.formatted(firstBed)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andReturn();
        long firstAssignment = Long.parseLong(objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("assignmentId").asText());
        assertThat(bedStatus(firstBed)).isEqualTo("OCCUPIED");

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-xfer-b-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"TRANSFER","reason":"在院转床"}
                                """.formatted(secondBed)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.bedId").value(Long.toString(secondBed)));

        assertThat(bedStatus(firstBed)).isEqualTo("CLEANING");
        assertThat(jdbcTemplate.queryForObject("SELECT cleaning_until FROM bed WHERE id = ?", Object.class, firstBed)).isNotNull();
        assertThat(jdbcTemplate.queryForObject("SELECT current_encounter_id FROM bed WHERE id = ?", Long.class, firstBed)).isNull();
        assertThat(bedStatus(secondBed)).isEqualTo("OCCUPIED");
        assertThat(jdbcTemplate.queryForObject("SELECT current_encounter_id FROM bed WHERE id = ?", Long.class, secondBed))
                .isEqualTo(encounterId);
        assertThat(assignmentStatus(firstAssignment)).isEqualTo("RELEASED");
        assertThat(jdbcTemplate.queryForObject("SELECT bed_id FROM inpatient_encounter WHERE id = ?", Long.class, encounterId))
                .isEqualTo(secondBed);
        assertThat(roomId).isPositive();

        // 重复住院拦截：第二名同患者住院记录创建前先关闭第一条。
        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = ?", encounterId);
        String rollbackTag = tag();
        long rollbackWard = createWard(admin, rollbackTag, false, List.of("802-01"));
        long rollbackBed = bedId(rollbackWard, "802-01");
        long rollbackEncounter = createEncounter(doctor, nurse, "10001", rollbackTag, true);
        BedAllocationService failing = localService(failOnEncounterUpdate(encounterRepository));
        runAs("2010", RoleCode.HEAD_NURSE, () -> assertThatThrownBy(() -> failing.assign(
                Long.toString(rollbackEncounter),
                "idem-t2b-rb-fail-" + rollbackTag,
                new BedAssignmentRequest(Long.toString(rollbackBed), null, "ADMISSION", "模拟写失败", null)
        )).isInstanceOf(IllegalStateException.class));

        assertThat(assignmentCount(rollbackEncounter)).isZero();
        assertThat(bedStatus(rollbackBed)).isEqualTo("AVAILABLE");

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + rollbackEncounter + "/bed-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-rb-ok-" + rollbackTag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"ADMISSION","reason":"回滚后重新占床"}
                                """.formatted(rollbackBed)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
        assertThat(assignmentCount(rollbackEncounter)).isEqualTo(1);
        assertThat(bedStatus(rollbackBed)).isEqualTo("OCCUPIED");
    }

    @Test
    @DisplayName("两名护士长并发抢最后一个临时加床名额时不能突破病区上限")
    void concurrentTemporaryBedsCannotPassWardLimit() throws Exception {
        String tag = tag();
        String admin = token("9001", RoleCode.ADMIN);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long wardId = createWard(admin, tag, false, List.of("803-01"));
        long roomId = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '803'", Long.class, wardId);
        mockMvc.perform(post("/api/inpatient/v1/wards/" + wardId + "/temporary-beds")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-cap-seed-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%d","bedCode":"803-J0","reason":"先占一个名额"}
                                """.formatted(roomId)))
                .andExpect(status().isCreated());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> first = pool.submit(() -> raceTempBed(nurse, wardId, roomId, "803-JA", "idem-t2b-cap-a-" + tag, ready, start));
            Future<MvcResult> second = pool.submit(() -> raceTempBed(nurse, wardId, roomId, "803-JB", "idem-t2b-cap-b-" + tag, ready, start));
            ready.await();
            start.countDown();
            MvcResult left = first.get();
            MvcResult right = second.get();
            List<Integer> statuses = List.of(left.getResponse().getStatus(), right.getResponse().getStatus());
            assertThat(statuses.stream().filter(code -> code == 201).count()).isEqualTo(1);
            for (MvcResult result : List.of(left, right)) {
                int http = result.getResponse().getStatus();
                if (http == 201) {
                    continue;
                }
                int code = objectMapper.readTree(result.getResponse().getContentAsString()).path("code").asInt();
                if (http == 403) {
                    assertThat(code).isEqualTo(ErrorCode.FORBIDDEN.getCode());
                } else {
                    assertThat(http).isEqualTo(409);
                    assertThat(code).isEqualTo(ErrorCode.VERSION_CONFLICT.getCode());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        Integer added = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM bed
                WHERE ward_id = ? AND is_added_bed = 1 AND status <> 'DISABLED' AND archived_at IS NULL
                """,
                Integer.class,
                wardId
        );
        assertThat(added).isEqualTo(2);
        assertThat(bedProperties.getWardTempBedLimit()).isEqualTo(2);
    }

    @Test
    @DisplayName("普通加床原因含 SECONDARY_REVIEW 时护士长仍可分配，停用后不泄露内部前缀")
    void keywordReasonDoesNotBecomeOverflowApproval() throws Exception {
        String tag = tag();
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long wardId = createWard(admin, tag, false, List.of("801-01"));
        long roomId = jdbcTemplate.queryForObject(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = '801'", Long.class, wardId);
        long encounterId = createEncounter(doctor, nurse, "10001", tag, false);
        String reason = "需要关注 SECONDARY_REVIEW 说明";

        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/wards/" + wardId + "/temporary-beds")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-kw-bed-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%d","bedCode":"801-J1","reason":"%s"}
                                """.formatted(roomId, reason)))
                .andExpect(status().isCreated())
                .andReturn();
        long tempBed = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("bedId").asText());
        String remark = jdbcTemplate.queryForObject("SELECT remark FROM bed WHERE id = ?", String.class, tempBed);
        assertThat(remark).doesNotStartWith("[CARELINK_APPROVAL:");
        assertThat(remark).contains("SECONDARY_REVIEW");

        MvcResult assigned = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-kw-asg-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"ADD_BED","reason":"分配含关键字的常规加床"}
                                """.formatted(tempBed)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode assignment = objectMapper.readTree(assigned.getResponse().getContentAsString()).path("data");
        assertThat(assignment.path("approvalLevel").asText()).isEqualTo("HEAD_NURSE");
        assertThat(assignment.path("secondaryApprovedBy").isNull()).isTrue();

        jdbcTemplate.update("UPDATE bed SET status = 'MAINTENANCE' WHERE id = ?", tempBed);
        MvcResult listed = mockMvc.perform(get("/api/inpatient/v1/wards/" + wardId + "/beds")
                        .header("Authorization", nurse)
                        .param("status", "MAINTENANCE"))
                .andExpect(status().isOk())
                .andReturn();
        String unavailable = null;
        for (JsonNode bed : objectMapper.readTree(listed.getResponse().getContentAsString()).path("data")) {
            if ("801-J1".equals(bed.path("bedCode").asText())) {
                unavailable = bed.path("unavailableReason").asText();
            }
        }
        assertThat(unavailable).isEqualTo(reason);
        assertThat(unavailable).doesNotContain("[CARELINK_APPROVAL:");
    }

    @Test
    @DisplayName("释放预检通过后版本被递增时，写事务内复核返回 50007 且不改数据")
    void staleReleaseVersionInsideTransactionRollsBack() throws Exception {
        String tag = tag();
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long wardId = createWard(admin, tag, false, List.of("801-01"));
        long bed = bedId(wardId, "801-01");
        long encounterId = createEncounter(doctor, nurse, "10001", tag, false);
        MvcResult assigned = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-toc-asg-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"ADMISSION","reason":"预留给版本复核"}
                                """.formatted(bed)))
                .andExpect(status().isCreated())
                .andReturn();
        long assignmentId = Long.parseLong(objectMapper.readTree(assigned.getResponse().getContentAsString())
                .path("data").path("assignmentId").asText());
        assertThat(assignmentStatus(assignmentId)).isEqualTo("RESERVED");
        assertThat(bedStatus(bed)).isEqualTo("RESERVED");

        BedAllocationService racing = localService(bedRepository, encounterRepository, bumpVersionOnLaterRead(assignmentMapper));
        runAs("2010", RoleCode.HEAD_NURSE, () -> assertThatThrownBy(() -> racing.release(
                Long.toString(assignmentId),
                "idem-t2b-toc-rel-" + tag,
                new ReasonRequest("预检后版本变化", 0L, null)
        )).isInstanceOf(DomainExceptions.ConcurrencyConflictException.class)
                .extracting(ex -> ((DomainExceptions.ConcurrencyConflictException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VERSION_CONFLICT));

        assertThat(assignmentStatus(assignmentId)).isEqualTo("RESERVED");
        assertThat(bedStatus(bed)).isEqualTo("RESERVED");
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM bed_assignment WHERE id = ?", Integer.class, assignmentId);

        mockMvc.perform(post("/api/inpatient/v1/bed-assignments/" + assignmentId + "/release")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-toc-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"版本复核后正常释放","version":%d}
                                """.formatted(version)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RELEASED"));
        assertThat(bedStatus(bed)).isEqualTo("AVAILABLE");
    }

    @Test
    @DisplayName("释放旧床更新 0 行时返回 50006，整笔释放回滚")
    void clearingBedWithNoRowReturnsBedConflict() throws Exception {
        String tag = tag();
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long wardId = createWard(admin, tag, false, List.of("801-01"));
        long bed = bedId(wardId, "801-01");
        long encounterId = createEncounter(doctor, nurse, "10002", tag, true);
        MvcResult assigned = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-bedc-asg-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","assignmentType":"ADMISSION","reason":"在院占床后模拟释放冲突"}
                                """.formatted(bed)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andReturn();
        long assignmentId = Long.parseLong(objectMapper.readTree(assigned.getResponse().getContentAsString())
                .path("data").path("assignmentId").asText());
        assertThat(bedStatus(bed)).isEqualTo("OCCUPIED");

        BedAllocationService failing = localService(failBedUpdate(bedRepository), encounterRepository, assignmentMapper);
        runAs("2010", RoleCode.HEAD_NURSE, () -> assertThatThrownBy(() -> failing.release(
                Long.toString(assignmentId),
                "idem-t2b-bedc-rel-" + tag,
                new ReasonRequest("模拟床位乐观锁失败", null, null)
        )).isInstanceOf(DomainExceptions.ConcurrencyConflictException.class)
                .extracting(ex -> ((DomainExceptions.ConcurrencyConflictException) ex).getErrorCode())
                .isEqualTo(ErrorCode.BED_CONFLICT));

        assertThat(assignmentStatus(assignmentId)).isEqualTo("ACTIVE");
        assertThat(bedStatus(bed)).isEqualTo("OCCUPIED");
        assertThat(jdbcTemplate.queryForObject("SELECT current_encounter_id FROM bed WHERE id = ?", Long.class, bed))
                .isEqualTo(encounterId);

        mockMvc.perform(post("/api/inpatient/v1/bed-assignments/" + assignmentId + "/release")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-bedc-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"冲突回滚后正常释放\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RELEASED"));
        assertThat(bedStatus(bed)).isEqualTo("CLEANING");
        assertThat(assignmentStatus(assignmentId)).isEqualTo("RELEASED");
    }

    @Test
    @DisplayName("C-04 不调用 AI 且房型输出名称；C-08 在 AI 抛错时降级为规则结果")
    void recommendationDegradesWhenAiFails() throws Exception {
        doThrow(new IllegalStateException("ai down")).when(stubAiPort).structured(any());
        String tag = tag();
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long wardId = createIsolationWard(admin, tag);
        long encounterId = createEncounter(doctor, nurse, "10001", tag, false);
        Set<String> realBeds = new HashSet<>(jdbcTemplate.query(
                "SELECT id FROM bed WHERE ward_id = ?",
                (rs, row) -> Long.toString(rs.getLong(1)),
                wardId));

        MvcResult beds = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-recommendations")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-ai-bed-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isolationRequired\": true, \"isolationType\": \"CONTACT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("RULE"))
                .andExpect(jsonPath("$.data.recommendationId").exists())
                .andReturn();
        JsonNode bedData = objectMapper.readTree(beds.getResponse().getContentAsString()).path("data");
        assertThat(bedData.path("candidates").findValuesAsText("bedCode")).doesNotContain("601-01");
        assertThat(bedData.path("candidates").size()).isGreaterThanOrEqualTo(1);
        for (JsonNode candidate : bedData.path("candidates")) {
            String bedId = candidate.path("bedId").asText();
            assertThat(realBeds).contains(bedId);
            assertThat(candidate.path("roomType").asText()).isEqualTo("回归房型");
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, Long.parseLong(bedId)))
                    .isEqualTo("AVAILABLE");
        }
        verify(stubAiPort, never()).structured(any());

        MvcResult doctors = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-recommendations")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-ai-doc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"departmentId\":\"1001\",\"specialtyCode\":\"心内\",\"includeWorkload\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recommendationId").exists())
                .andReturn();
        List<String> doctorIds = objectMapper.readTree(doctors.getResponse().getContentAsString())
                .path("data").path("candidates").findValuesAsText("doctorId");
        assertThat(doctorIds).contains("3003", "3004").doesNotContain("3002", "DOC-01");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ?", Integer.class, encounterId)).isZero();
        String recommendationId = objectMapper.readTree(doctors.getResponse().getContentAsString())
                .path("data").path("recommendationId").asText();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT engine FROM ai_recommendation WHERE id = ?", String.class, Long.parseLong(recommendationId)))
                .isEqualTo("RULE");
        verify(stubAiPort, times(1)).structured(any());
    }

    private MvcResult raceTempBed(
            String nurse,
            long wardId,
            long roomId,
            String bedCode,
            String key,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {
        ready.countDown();
        start.await();
        return mockMvc.perform(post("/api/inpatient/v1/wards/" + wardId + "/temporary-beds")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%d","bedCode":"%s","reason":"并发加床"}
                                """.formatted(roomId, bedCode)))
                .andReturn();
    }

    private BedAllocationService localService(InpatientEncounterRepository encounters) {
        return localService(bedRepository, encounters, assignmentMapper);
    }

    private BedAllocationService localService(
            BedRepository beds,
            InpatientEncounterRepository encounters,
            BedAssignmentMapper assignments
    ) {
        return new BedAllocationService(
                beds,
                roomMapper,
                wardRepository,
                roomTypeMapper,
                careLevelMapper,
                encounters,
                assignments,
                recommendationMapper,
                patientPort,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                transactionManager,
                bedProperties,
                applicationMapper
        );
    }

    private BedAssignmentMapper bumpVersionOnLaterRead(BedAssignmentMapper delegate) {
        AtomicInteger reads = new AtomicInteger();
        return (BedAssignmentMapper) Proxy.newProxyInstance(
                BedAssignmentMapper.class.getClassLoader(),
                new Class<?>[]{BedAssignmentMapper.class},
                (proxy, method, args) -> {
                    if ("selectById".equals(method.getName()) && reads.incrementAndGet() >= 2 && args != null && args.length > 0) {
                        jdbcTemplate.update("UPDATE bed_assignment SET version = version + 1 WHERE id = ?", args[0]);
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        Throwable cause = ex.getCause();
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        if (cause instanceof Error error) {
                            throw error;
                        }
                        throw new IllegalStateException(cause);
                    }
                }
        );
    }

    private static BedRepository failBedUpdate(BedRepository delegate) {
        return (BedRepository) Proxy.newProxyInstance(
                BedRepository.class.getClassLoader(),
                new Class<?>[]{BedRepository.class},
                (proxy, method, args) -> {
                    if ("update".equals(method.getName())) {
                        return 0;
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        Throwable cause = ex.getCause();
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        if (cause instanceof Error error) {
                            throw error;
                        }
                        throw new IllegalStateException(cause);
                    }
                }
        );
    }

    private static InpatientEncounterRepository failOnEncounterUpdate(InpatientEncounterRepository delegate) {
        return (InpatientEncounterRepository) Proxy.newProxyInstance(
                InpatientEncounterRepository.class.getClassLoader(),
                new Class<?>[]{InpatientEncounterRepository.class},
                (proxy, method, args) -> {
                    if ("update".equals(method.getName()) || "updateById".equals(method.getName())) {
                        throw new IllegalStateException("模拟住院记录更新失败");
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException ex) {
                        Throwable cause = ex.getCause();
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        if (cause instanceof Error error) {
                            throw error;
                        }
                        throw new IllegalStateException(cause);
                    }
                }
        );
    }

    private void runAs(String userId, RoleCode role, Runnable action) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private long createWard(String admin, String tag, boolean isolation, List<String> bedCodes) throws Exception {
        String roomTypeId = createRoomType(admin, tag);
        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2b-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-T2B-%s",
                                  "wardName": "T2B回归病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": %s,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag, isolation)))
                .andExpect(status().isCreated())
                .andReturn();
        long wardId = Long.parseLong(objectMapper.readTree(wardRes.getResponse().getContentAsString())
                .path("data").path("wardId").asText());
        wardIds.add(wardId);
        StringBuilder beds = new StringBuilder();
        for (int i = 0; i < bedCodes.size(); i++) {
            if (i > 0) {
                beds.append(',');
            }
            beds.append("""
                    {"bedCode":"%s","bedType":"STANDARD","status":"AVAILABLE"}
                    """.formatted(bedCodes.get(i)));
        }
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2b-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "%s",
                                      "roomTypeId": "%s",
                                      "floorNo": "8F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "NONE",
                                      "beds": [%s]
                                    }
                                  ]
                                }
                                """.formatted(isolation ? "602" : (bedCodes.get(0).startsWith("802") ? "802" : "803".equals(roomNoOf(bedCodes)) ? "803" : "801"), roomTypeId, beds)))
                .andExpect(status().isOk());
        return wardId;
    }

    private long createIsolationWard(String admin, String tag) throws Exception {
        String roomTypeId = createRoomType(admin, tag);
        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2b-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "wardCode": "W-T2B-%s",
                                  "wardName": "T2B隔离病区",
                                  "departmentId": "1001",
                                  "genderPolicy": "MIXED",
                                  "isolationSupported": true,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        long wardId = Long.parseLong(objectMapper.readTree(wardRes.getResponse().getContentAsString())
                .path("data").path("wardId").asText());
        wardIds.add(wardId);
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2b-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "rooms": [
                                    {
                                      "roomNo": "601",
                                      "roomTypeId": "%s",
                                      "floorNo": "6F",
                                      "genderRestriction": "FEMALE",
                                      "isolationLevel": "NONE",
                                      "beds": [{"bedCode":"601-01","bedType":"STANDARD","status":"AVAILABLE"}]
                                    },
                                    {
                                      "roomNo": "602",
                                      "roomTypeId": "%s",
                                      "floorNo": "6F",
                                      "genderRestriction": "MIXED",
                                      "isolationLevel": "CONTACT",
                                      "beds": [
                                        {"bedCode":"602-01","bedType":"STANDARD","status":"AVAILABLE"},
                                        {"bedCode":"602-02","bedType":"STANDARD","status":"AVAILABLE"}
                                      ]
                                    }
                                  ]
                                }
                                """.formatted(roomTypeId, roomTypeId)))
                .andExpect(status().isOk());
        return wardId;
    }

    private String createRoomType(String admin, String tag) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2b-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "typeCode": "T2B%s",
                                  "typeName": "回归房型",
                                  "bedCount": 2,
                                  "dailyFee": 120.00,
                                  "status": "ACTIVE"
                                }
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));
        return roomTypeId;
    }

    private long createEncounter(String doctor, String nurse, String patientId, String tag, boolean inHospital) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2b-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "T2B回归入院"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        long appId = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
        appIds.add(appId);
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2b-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        long encounterId = Long.parseLong(objectMapper.readTree(accepted.getResponse().getContentAsString())
                .path("data").path("encounterId").asText());
        encounterIds.add(encounterId);
        if (inHospital) {
            jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'IN_HOSPITAL' WHERE id = ?", encounterId);
        }
        return encounterId;
    }

    private long bedId(long wardId, String bedNo) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, wardId, bedNo);
    }

    private String bedStatus(long bedId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, bedId);
    }

    private String assignmentStatus(long assignmentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bed_assignment WHERE id = ?", String.class, assignmentId);
    }

    private Integer assignmentCount(long encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bed_assignment WHERE encounter_id = ?", Integer.class, encounterId);
    }

    private static String roomNoOf(List<String> bedCodes) {
        String code = bedCodes.get(0);
        int dash = code.indexOf('-');
        return dash < 0 ? code : code.substring(0, dash);
    }

    private static String tag() {
        return Long.toString(System.nanoTime(), 36);
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }
}
