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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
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

    private List<String> idsOf(String doctor, String patientId, String status, String keyword) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .param("patientId", patientId)
                        .param("status", status)
                        .param("keyword", keyword)
                        .param("size", "100"))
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
