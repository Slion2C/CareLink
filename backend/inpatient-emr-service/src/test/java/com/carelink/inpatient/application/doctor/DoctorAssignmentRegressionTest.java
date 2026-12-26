package com.carelink.inpatient.application.doctor;

import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignmentRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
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
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T2B 医生分配回归：冻结响应字段、历史姓名降级，以及同角色并发只有一条生效记录。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DoctorAssignmentRegressionTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private DoctorAssignmentService doctorAssignmentService;
    @SpyBean private StubStaffPort stubStaffPort;

    private final List<Long> appIds = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        reset(stubStaffPort);
        for (Long encounterId : encounterIds) {
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM ai_recommendation WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        }
        for (Long appId : appIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        encounterIds.clear();
        appIds.clear();
    }

    @Test
    @DisplayName("分配响应不含契约外字段；历史姓名批量查询失败时保留空姓名")
    void assignmentResponseOmitsExtraFieldsAndHistoryDegrades() throws Exception {
        String tag = tag();
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long encounterId = createEncounter(doctor, nurse, "10001", tag);

        MvcResult assigned = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-doc-dto-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"doctorId":"3003","role":"ATTENDING","workloadSnapshot":2,"recommendationId":null}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode data = objectMapper.readTree(assigned.getResponse().getContentAsString()).path("data");
        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).contains("assignmentId", "doctorId", "doctorName", "role", "status", "source", "version")
                .doesNotContain("recommendationId", "workloadSnapshot");
        assertThat(data.path("doctorName").asText()).isEqualTo("张志强");
        assertThat(data.path("version").isIntegralNumber()).isTrue();
        assertThat(data.path("version").asInt()).isZero();

        MvcResult history = mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", nurse))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rows = objectMapper.readTree(history.getResponse().getContentAsString()).path("data");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).path("doctorName").asText()).isEqualTo("张志强");

        doThrow(new DomainExceptions.ExternalServiceException("staff down"))
                .when(stubStaffPort).searchDoctors(any());
        MvcResult degraded = mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", nurse))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(degraded.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        assertThat(body.path("data").get(0).path("doctorName").isNull()).isTrue();
    }

    @Test
    @DisplayName("并发改派 CONSULTANT 与 ATTENDING 时，每个角色最终只有一条 ACTIVE")
    void concurrentReassignKeepsOneActivePerRole() throws Exception {
        String tag = tag();
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long encounterId = createEncounter(doctor, nurse, "10002", tag);
        assign(encounterId, "3003", "CONSULTANT", "idem-t2b-doc-c-seed-" + tag);
        List<Integer> consultant = race(encounterId, "CONSULTANT", "3004", "3003", tag);
        assertOneActive(encounterId, "CONSULTANT", consultant);

        assign(encounterId, "3003", "ATTENDING", "idem-t2b-doc-a-seed-" + tag);
        List<Integer> attending = race(encounterId, "ATTENDING", "3004", "3003", tag);
        assertOneActive(encounterId, "ATTENDING", attending);
    }

    private void assertOneActive(long encounterId, String role, List<Integer> codes) {
        assertThat(codes).allMatch(code -> code == 201 || code == ErrorCode.VERSION_CONFLICT.getCode());
        assertThat(codes).contains(201);
        Integer active = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ? AND role = ? AND status = 'ACTIVE'",
                Integer.class, encounterId, role);
        Integer ended = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ? AND role = ? AND status = 'ENDED'",
                Integer.class, encounterId, role);
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ? AND role = ?",
                Integer.class, encounterId, role);
        assertThat(active).isEqualTo(1);
        assertThat(ended).isGreaterThanOrEqualTo(1);
        assertThat(total).isEqualTo(active + ended);
    }

    private List<Integer> race(long encounterId, String role, String leftDoctor, String rightDoctor, String tag) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> left = pool.submit(() -> assignCode(
                    encounterId, leftDoctor, role, "idem-t2b-doc-" + role + "-l-" + tag, ready, start));
            Future<Integer> right = pool.submit(() -> assignCode(
                    encounterId, rightDoctor, role, "idem-t2b-doc-" + role + "-r-" + tag, ready, start));
            ready.await();
            start.countDown();
            return List.of(left.get(), right.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private int assignCode(
            long encounterId,
            String doctorId,
            String role,
            String key,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {
        ready.countDown();
        start.await();
        try {
            assign(encounterId, doctorId, role, key);
            return 201;
        } catch (DomainExceptions.ConcurrencyConflictException ex) {
            return ex.getErrorCode().getCode();
        }
    }

    private void assign(long encounterId, String doctorId, String role, String key) {
        // D-13 主任本人分配直接生效；护士长分配为 PENDING 待主任确认（另有批次B覆盖）
        runAs("2004", RoleCode.CHIEF, () -> doctorAssignmentService.assign(
                Long.toString(encounterId),
                key,
                new DoctorAssignmentRequest(doctorId, role, null, null)
        ));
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

    private long createEncounter(String doctor, String nurse, String patientId, String tag) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2b-doc-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "%s",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "T2B医生回归入院"
                                }
                                """.formatted(patientId)))
                .andExpect(status().isCreated())
                .andReturn();
        long appId = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
        appIds.add(appId);
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2b-doc-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2b-doc-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        long encounterId = Long.parseLong(objectMapper.readTree(accepted.getResponse().getContentAsString())
                .path("data").path("encounterId").asText());
        encounterIds.add(encounterId);
        return encounterId;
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
