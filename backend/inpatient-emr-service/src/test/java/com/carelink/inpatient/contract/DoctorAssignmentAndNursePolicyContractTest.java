package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.application.nursing.InpatientNursePolicy;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY T2B 模块 C（C-08~C-11）责任医生推荐/分配/接诊/历史及住院护士准入策略契约红灯测试（严禁 Grok 删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DoctorAssignmentAndNursePolicyContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private InpatientNursePolicy inpatientNursePolicy;

    private String tokenFor(String userId, RoleCode role, String departmentId) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), departmentId, "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String createEncounter(String doctorToken, String headNurseToken, String suffix) throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-doc-app-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "INTERNAL",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "责任医生分配测试"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-doc-sub-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());

        MvcResult acceptRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurseToken)
                        .header("Idempotency-Key", "idem-doc-acc-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(acceptRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
    }

    @Test
    @DisplayName("C-08~C-11：医生推荐不落分配、COM-07 跨科拦截、同角色调整保留 ENDED 历史、仅被分配医生本人可接诊确认")
    void doctorRecommendAssignReassignAcceptAndHistory() throws Exception {
        String resident2001 = tokenFor("2001", RoleCode.RESIDENT, "1001");
        String headNurse = tokenFor("2010", RoleCode.HEAD_NURSE, "1001");
        String chief2004 = tokenFor("2004", RoleCode.CHIEF, "1001");

        String encounterId = createEncounter(resident2001, headNurse, "D1");

        // C-08 责任医生推荐：返回 1001 科室候选，不直接写入 doctor_assignment
        MvcResult recRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-recommendations")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c08-rec-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"departmentId\": \"1001\", \"specialtyCode\": \"心内\", \"includeWorkload\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recommendationId", notNullValue()))
                .andExpect(jsonPath("$.data.candidates.length()", greaterThanOrEqualTo(1)))
                .andReturn();
        String recommendationId = objectMapper.readTree(recRes.getResponse().getContentAsString())
                .path("data").path("recommendationId").asText();

        Integer countAfterRec = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ?",
                Integer.class, Long.parseLong(encounterId)
        );
        assertThat(countAfterRec).isZero();

        // C-09 分配非 1001 科室医生 3002（仅授权 1002）-> COM-07 拦截 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c09-wrong-dept")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\": \"3002\", \"role\": \"ATTENDING\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // C-09 采纳推荐分配主治医生 3003 -> 201 PENDING（D-13 主任确认后生效）+ source=AI_SUGGESTED
        MvcResult assign1Res = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c09-assign-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "doctorId": "3003",
                                  "role": "ATTENDING",
                                  "recommendationId": "%s"
                                }
                                """.formatted(recommendationId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.doctorId", is("3003")))
                .andExpect(jsonPath("$.data.status", is("PENDING")))
                .andExpect(jsonPath("$.data.source", is("AI_SUGGESTED")))
                .andReturn();
        JsonNode assign1 = objectMapper.readTree(assign1Res.getResponse().getContentAsString()).path("data");
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + assign1.path("assignmentId").asText() + "/confirm")
                        .header("Authorization", chief2004)
                        .header("Idempotency-Key", "idem-c09-confirm-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + assign1.path("version").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));

        // C-09 调整 ATTENDING 为主任 3004 -> 先 PENDING，主任确认后旧记录 ENDED、新记录 ACTIVE 且同步 encounter
        MvcResult assign2Res = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-c09-assign-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\": \"3004\", \"role\": \"ATTENDING\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.doctorId", is("3004")))
                .andExpect(jsonPath("$.data.status", is("PENDING")))
                .andReturn();
        JsonNode assign2 = objectMapper.readTree(assign2Res.getResponse().getContentAsString()).path("data");
        String assign2Id = assign2.path("assignmentId").asText();
        MvcResult confirm2Res = mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + assign2Id + "/confirm")
                        .header("Authorization", chief2004)
                        .header("Idempotency-Key", "idem-c09-confirm-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + assign2.path("version").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andReturn();
        long assign2Ver = objectMapper.readTree(confirm2Res.getResponse().getContentAsString())
                .path("data").path("version").asLong();

        Long encounterAttendingId = jdbcTemplate.queryForObject(
                "SELECT attending_doctor_id FROM inpatient_encounter WHERE id = ?",
                Long.class, Long.parseLong(encounterId)
        );
        assertThat(encounterAttendingId).isEqualTo(3004L);

        // C-10 非本人（2001/3001）替 3004 接诊确认 -> 403 / 50003
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + assign2Id + "/accept")
                        .header("Authorization", resident2001)
                        .header("Idempotency-Key", "idem-c10-wrong-doc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + assign2Ver + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // C-10 本人但版本过期 -> 409 / 50007
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + assign2Id + "/accept")
                        .header("Authorization", chief2004)
                        .header("Idempotency-Key", "idem-c10-bad-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 99}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // C-10 本人（2004 -> 3004）正常接诊确认 -> 200
        mockMvc.perform(post("/api/inpatient/v1/doctor-assignments/" + assign2Id + "/accept")
                        .header("Authorization", chief2004)
                        .header("Idempotency-Key", "idem-c10-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + assign2Ver + ", \"comment\": \"已接诊查看患者资料\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.doctorId", is("3004")))
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));

        // C-11 查看分配历史 -> 包含旧 ENDED + 新 ACTIVE 至少 2 条
        mockMvc.perform(get("/api/inpatient/v1/encounters/" + encounterId + "/doctor-assignments")
                        .header("Authorization", headNurse))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()", greaterThanOrEqualTo(2)));
    }

    @Test
    @DisplayName("住院护士准入策略（COM-15）：放行 INPATIENT 与 BOTH，硬拒绝仅门诊护士 OUTPATIENT")
    void inpatientNursePolicyMustRejectOutpatientOnlyNurse() {
        assertThat(inpatientNursePolicy.requireEligibleInpatientNurse("4011", "1001").nurseType()).isEqualTo("INPATIENT");
        assertThat(inpatientNursePolicy.requireEligibleInpatientNurse("4012", "1001").nurseType()).isEqualTo("BOTH");
        assertThat(inpatientNursePolicy.listEligibleNurses("1001", 1, 20).items())
                .extracting("nurseType")
                .contains("INPATIENT", "BOTH")
                .doesNotContain("OUTPATIENT");

        assertThatThrownBy(() -> inpatientNursePolicy.requireEligibleInpatientNurse("4013", "1001"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }
}
