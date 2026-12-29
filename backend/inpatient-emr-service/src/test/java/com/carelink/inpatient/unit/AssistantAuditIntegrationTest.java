package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AssistantAuditIntegrationTest {
    private static final String URL = "/api/inpatient/v1/ai/assistant/audit";
    @Autowired private MockMvc mvc;
    @Autowired private JwtTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    @Test
    void auditRequiresAuthenticatedStaff() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isUnauthorized());
        mvc.perform(get(URL).header("Authorization", token("10001", RoleCode.PATIENT)))
                .andExpect(status().isForbidden());
    }

    @Test
    void clinicianSeesOwnHistoryWhileQualityOfficerCanReviewBoth() throws Exception {
        String own = insertAudit("2001");
        String other = insertAudit("2003");
        mvc.perform(get(URL).header("Authorization", token("2001", RoleCode.RESIDENT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].message", hasItem(own)))
                .andExpect(jsonPath("$.data[*].message", not(hasItem(other))));
        mvc.perform(get(URL).header("Authorization", token("8001", RoleCode.QC_OFFICER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].message", hasItem(own)))
                .andExpect(jsonPath("$.data[*].message", hasItem(other)));
    }

    private String insertAudit(String userId) throws Exception {
        long id = IdWorker.getId();
        String message = "audit-test-" + id;
        jdbc.update("""
                INSERT INTO ai_tool_call (id, trace_id, tool_name, tool_version, call_mode,
                    request_args_json, response_summary_json, status, started_at, finished_at, duration_ms, version)
                VALUES (?, ?, 'assistant_chat', '1', 'ASSISTANT', ?, '{}', 'SUCCEEDED',
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1, 0)
                """, id, message, json.writeValueAsString(Map.of("userId", userId, "message", message)));
        return message;
    }

    private String token(String userId, RoleCode role) {
        var actor = new AuthenticatedActor(userId, role.name(), Set.of(role), Set.of("W01"), "1001", "JWT");
        return "Bearer " + tokens.issueToken(actor, Duration.ofMinutes(10));
    }
}
