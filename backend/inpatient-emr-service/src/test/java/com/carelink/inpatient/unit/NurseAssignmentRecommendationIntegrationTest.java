package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class NurseAssignmentRecommendationIntegrationTest {

    private final long wardId = IdWorker.getId();
    private final LocalDateTime plannedUtc = LocalDateTime.of(2026, 12, 10, 2, 0);
    @Autowired private MockMvc mvc;
    @Autowired private JwtTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @MockBean private AiPort ai;

    @BeforeEach
    void createWard() {
        jdbc.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy,
                                  isolation_supported, status, sort_no, created_at, updated_at, version)
                VALUES (?, ?, '派工测试病区', 1001, 'MIXED', 0, 'ACTIVE', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, wardId, "W-" + wardId);
    }

    @Test
    void noEligibleTasksReturnsEmptyListWithoutCallingRankingService() throws Exception {
        task(301L, "DAY", "CANCELLED", plannedUtc);
        task(302L, "NIGHT", "ASSIGNED", plannedUtc);
        task(303L, "DAY", "ASSIGNED", plannedUtc.minusDays(1));
        task(null, "DAY", "PENDING", plannedUtc);

        recommend(RoleCode.HEAD_NURSE, "DAY")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("RULE"))
                .andExpect(jsonPath("$.data.candidates").isArray())
                .andExpect(jsonPath("$.data.candidates").isEmpty());
        verifyNoInteractions(ai);
    }

    @Test
    void unavailableRankingFallsBackToShiftWorkloadWithoutAssigningTasks() throws Exception {
        task(301L, "DAY", "ASSIGNED", plannedUtc);
        task(301L, "DAY", "IN_PROGRESS", plannedUtc);
        task(302L, "DAY", "COMPLETED", plannedUtc);
        task(302L, "NIGHT", "ASSIGNED", plannedUtc);
        long unassigned = task(null, "DAY", "PENDING", plannedUtc);
        when(ai.structured(any())).thenThrow(new IllegalStateException("ranking unavailable"));

        recommend(RoleCode.HEAD_NURSE, "DAY")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("RULE"))
                .andExpect(jsonPath("$.data.candidates[*].nurseId", contains("302", "301")))
                .andExpect(jsonPath("$.data.candidates[0].taskCompleted").value(1))
                .andExpect(jsonPath("$.data.candidates[0].taskPending").value(0))
                .andExpect(jsonPath("$.data.candidates[1].taskPending").value(2));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM execution_task WHERE id = ? AND assigned_nurse_id IS NULL
                AND status = 'PENDING' AND version = 0
                """, Integer.class, unassigned)).isOne();
    }

    @Test
    void partialRankingKeepsOtherCandidatesAndExcludesUnknownNurses() throws Exception {
        task(301L, "DAY", "ASSIGNED", plannedUtc);
        task(302L, "DAY", "COMPLETED", plannedUtc);
        when(ai.structured(any())).thenReturn(new AiPort.AiStructuredResponse(
                "test", "stub", "1", json.readTree("""
                {"ranking":[{"nurseId":"999"},{"nurseId":"301","reason":"熟悉任务"}]}
                """)));

        recommend(RoleCode.HEAD_NURSE, "DAY")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engine").value("HYBRID"))
                .andExpect(jsonPath("$.data.candidates[*].nurseId", contains("301", "302")))
                .andExpect(jsonPath("$.data.candidates[0].reasons[0]").value("熟悉任务"));
    }

    @Test
    void invalidShiftIsRejectedRatherThanReturningAllShifts() throws Exception {
        recommend(RoleCode.HEAD_NURSE, "UNKNOWN")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(50001));
        verifyNoInteractions(ai);
    }

    @Test
    void ordinaryNurseCannotRequestWardWideRecommendations() throws Exception {
        recommend(RoleCode.NURSE, "DAY")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(50003));
        verifyNoInteractions(ai);
    }

    private ResultActions recommend(RoleCode role, String shift) throws Exception {
        var actor = new AuthenticatedActor("2010", role.name(), Set.of(role),
                Set.of(Long.toString(wardId)), "1001", "JWT");
        return mvc.perform(get("/api/inpatient/v1/wards/{id}/nurse-assignment-recommendation", wardId)
                .header("Authorization", "Bearer " + tokens.issueToken(actor, Duration.ofMinutes(10)))
                .param("date", "2026-12-10").param("shiftCode", shift));
    }

    private long task(Long nurseId, String shift, String status, LocalDateTime plannedAt) {
        long id = IdWorker.getId();
        jdbc.update("""
                INSERT INTO execution_task (id, plan_id, encounter_id, ward_id, task_type, title,
                    assigned_nurse_id, shift_code, planned_at, status, high_risk, points, version)
                VALUES (?, ?, ?, ?, 'NURSING_CARE', '日常护理', ?, ?, ?, ?, 0, 1.00, 0)
                """, id, id, IdWorker.getId(), wardId, nurseId, shift, plannedAt, status);
        return id;
    }
}
