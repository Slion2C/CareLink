package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class CompensationAdminIntegrationTest {

    private static final String TASKS = "/api/inpatient/v1/admin/compensation-tasks";
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtTokenService tokens;

    @Test
    void adminRevivesFailedTaskOnceAndItLeavesTheDeadLetterList() throws Exception {
        long id = failedTask();
        String admin = authorization(RoleCode.ADMIN);
        mvc.perform(get(TASKS + "/dead-letters").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", hasItem(Long.toString(id))));

        mvc.perform(post(TASKS + "/{id}/revive", id).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(Long.toString(id)))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.attempts").value(0));
        mvc.perform(get(TASKS + "/dead-letters").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", not(hasItem(Long.toString(id)))));
        mvc.perform(post(TASKS + "/{id}/revive", id).header("Authorization", admin))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM compensation_task WHERE id = ? AND status = 'PENDING'
                AND attempts = 0 AND last_error IS NULL AND version = 1
                """, Integer.class, id)).isOne();
    }

    @Test
    void doctorCannotListOrReviveFailedTasks() throws Exception {
        long id = failedTask();
        String doctor = authorization(RoleCode.DOCTOR);
        mvc.perform(get(TASKS + "/dead-letters").header("Authorization", doctor))
                .andExpect(status().isForbidden());
        mvc.perform(post(TASKS + "/{id}/revive", id).header("Authorization", doctor))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM compensation_task WHERE id = ? AND status = 'FAILED'
                AND attempts = 5 AND last_error = 'timeout' AND version = 0
                """, Integer.class, id)).isOne();
    }

    @Test
    void unknownTaskReturnsNotFound() throws Exception {
        mvc.perform(post(TASKS + "/{id}/revive", IdWorker.getId())
                        .header("Authorization", authorization(RoleCode.ADMIN)))
                .andExpect(status().isNotFound());
    }

    private long failedTask() {
        long id = IdWorker.getId();
        jdbc.update("""
                INSERT INTO compensation_task
                    (id, task_type, dedupe_key, payload_json, status, attempts, last_error, next_retry_at)
                VALUES (?, 'NOTIFICATION', ?, '{}', 'FAILED', 5, 'timeout', CURRENT_TIMESTAMP)
                """, id, "test-revive-" + id);
        return id;
    }

    private String authorization(RoleCode role) {
        return "Bearer " + tokens.issueToken(new AuthenticatedActor(
                "7010", role.name(), Set.of(role), Set.of("10"), "1001", "JWT"), Duration.ofMinutes(10));
    }
}
