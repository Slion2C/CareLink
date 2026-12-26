package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A-02 关键字按字面匹配，非法状态直接 400。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AdmissionQueryTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("非法申请状态返回 400/50001")
    void illegalStatusIsRejected() throws Exception {
        mockMvc.perform(get("/api/inpatient/v1/admission-applications")
                        .header("Authorization", token("2001", RoleCode.RESIDENT))
                        .param("status", "NOPE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
    }

    @Test
    @DisplayName("关键字里的百分号和下划线按字面匹配，不充当通配符")
    void keywordWildcardsAreLiteral() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        String plainId = create(doctor, "idem-t2a2-q-plain", "T2A2QUERY tokenAlphaUnique", null);
        String percentId = create(doctor, "idem-t2a2-q-pct", "T2A2QUERY 100%done", "含百分号");

        assertThat(idsOf(doctor, "10002", "DRAFT", "%")).contains(percentId).doesNotContain(plainId);
        assertThat(idsOf(doctor, "10002", "DRAFT", "_")).doesNotContain(plainId);
        assertThat(idsOf(doctor, "10002", "DRAFT", "tokenAlphaUnique")).contains(plainId);
        assertThat(idsOf(doctor, "10002", "DRAFT", "100%done")).contains(percentId);
    }

    @Test
    @DisplayName("入院队列按紧急度→提交时间排序且分页前排序，紧急申请不被截断")
    void queueOrdersByUrgencyThenSubmittedAtBeforePaging() throws Exception {
        String tag = "QUEUEORD" + System.nanoTime();
        LocalDateTime base = LocalDateTime.of(2026, 12, 20, 8, 0);
        // 插入顺序与期望顺序相反：普通最早提交、绿通最晚提交，紧急度必须压过提交时间。
        long normalEarly = insertApplication(tag, "OUTPATIENT", "NORMAL", 0, "SUBMITTED", base.plusHours(1));
        long normalLate = insertApplication(tag, "OUTPATIENT", "NORMAL", 0, "SUBMITTED", base.plusHours(2));
        long urgent = insertApplication(tag, "OUTPATIENT", "URGENT", 0, "SUBMITTED", base);
        long priorityEmergency = insertApplication(tag, "INTERNAL", "EMERGENCY", 0, "SUBMITTED", base.plusHours(4));
        long sourceEmergency = insertApplication(tag, "EMERGENCY", "NORMAL", 0, "SUBMITTED", base.plusHours(3));
        long green = insertApplication(tag, "EMERGENCY", "NORMAL", 1, "SUBMITTED", base.plusHours(5));
        long admittedGreen = insertApplication(tag, "EMERGENCY", "EMERGENCY", 1, "ADMITTED", base.minusHours(1));

        String doctor = token("2001", RoleCode.RESIDENT);
        // 全量待接收：绿通 → 急诊（同级提交升序）→ 加急 → 普通（提交升序）
        assertThat(idsOf(doctor, null, "SUBMITTED", tag)).containsExactly(
                Long.toString(green),
                Long.toString(sourceEmergency),
                Long.toString(priorityEmergency),
                Long.toString(urgent),
                Long.toString(normalEarly),
                Long.toString(normalLate));
        // 分页在排序之后：第一页只有 2 条时也必须是绿通与急诊，不被普通申请截断。
        MvcResult firstPage = mockMvc.perform(get("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .param("status", "SUBMITTED")
                        .param("keyword", tag)
                        .param("page", "1")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(firstPage.getResponse().getContentAsString())
                .path("data").path("items");
        List<String> firstPageIds = new ArrayList<>();
        items.forEach(item -> firstPageIds.add(item.path("applicationId").asText()));
        assertThat(firstPageIds).containsExactly(Long.toString(green), Long.toString(sourceEmergency));
        // 不带状态筛选时待接收仍优先于已入院的绿通历史单。
        List<String> all = idsOf(doctor, null, null, tag);
        assertThat(all.get(0)).isEqualTo(Long.toString(green));
        assertThat(all.get(all.size() - 1)).isEqualTo(Long.toString(admittedGreen));
    }

    private long insertApplication(
            String tag, String sourceType, String priority, int greenChannel,
            String status, LocalDateTime submittedAt) {
        long id = 991_000_000_000L + Math.abs((tag + sourceType + priority + status + submittedAt).hashCode());
        jdbcTemplate.update("""
                INSERT INTO inpatient_application
                  (id, apply_no, patient_id, source_type, applicant_doctor_id, applicant_department_id,
                   target_department_id, admission_reason, priority, status, submitted_at,
                   green_channel, severity, created_at, updated_at, version)
                VALUES (?, ?, 990001, ?, 2001, 1001, 1001, ?, ?, ?, ?, ?, 'STABLE', ?, ?, 0)
                """,
                id, "ZYSQ" + id, sourceType, tag + " 入院理由", priority, status,
                submittedAt, greenChannel, submittedAt, submittedAt);
        return id;
    }

    private List<String> idsOf(String doctor, String patientId, String status, String keyword) throws Exception {
        var request = get("/api/inpatient/v1/admission-applications")
                .header("Authorization", doctor)
                .param("keyword", keyword)
                .param("size", "100");
        if (patientId != null) {
            request.param("patientId", patientId);
        }
        if (status != null) {
            request.param("status", status);
        }
        MvcResult result = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("items");
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.path("applicationId").asText()));
        return ids;
    }

    private String create(String doctor, String key, String reason, String diagnosisName) throws Exception {
        String diagnosis = diagnosisName == null ? "" : ", \"preliminaryDiagnosisName\": \"" + diagnosisName + "\"";
        String body = """
                {
                  "patientId": "10002",
                  "sourceType": "INTERNAL",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "%s"%s
                }
                """.formatted(reason, diagnosis);
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.rejectedAt").doesNotExist())
                .andExpect(jsonPath("$.data.cancelReason").doesNotExist())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText();
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }
}
