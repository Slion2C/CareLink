package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 高危1 回归：已在院/待出院/预住院患者不得重复收住院；
 * 新建（含门诊收住院）、提交、安置推荐、接收、正式入院各入口均拦截，已出院放行。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DuplicateAdmissionGuardTest {

    private static final long WARD_ID = 92901L;
    private static final long BED_ID = 94901L;

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void fixtures() {
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy,
                                  isolation_supported, status, sort_no, version)
                VALUES (?, 'W-DUP1', '心内一病区', 1001, 'MIXED', 0, 'ACTIVE', 0, 0)
                """, WARD_ID);
        jdbcTemplate.update("""
                INSERT INTO bed (id, ward_id, room_id, bed_no, bed_type, status, is_added_bed, is_locked, version)
                VALUES (?, ?, 93901, '12', 'STANDARD', 'OCCUPIED', 0, 0, 0)
                """, BED_ID, WARD_ID);
    }

    @Test
    @DisplayName("已在院患者门诊收住院新建申请被拒，提示含住院号与病区/床位且不落申请")
    void inHospitalPatientCannotCreateApplication() throws Exception {
        insertEncounter(989101L, 989201L, 10001L, "IP-DUP-IN-001", "IN_HOSPITAL");
        String doctor = token("2001", RoleCode.RESIDENT);

        mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-dup-create-in")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "10001",
                                  "sourceType": "OUTPATIENT",
                                  "sourceRegistrationId": "50001",
                                  "targetDepartmentId": "1001",
                                  "applicantDepartmentId": "1001",
                                  "admissionReason": "DUP1 已在院重复收住院"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("已在院")))
                .andExpect(jsonPath("$.message", containsString("IP-DUP-IN-001")))
                .andExpect(jsonPath("$.message", containsString("心内一病区")))
                .andExpect(jsonPath("$.message", containsString("12床")))
                .andExpect(jsonPath("$.message", containsString("不能重复收住院")));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_application WHERE admission_reason LIKE 'DUP1%'", Long.class))
                .isZero();
    }

    @Test
    @DisplayName("草稿后患者待出院结算则提交被拒；出院完成后同一草稿可提交")
    void pendingDischargeBlocksSubmitUntilDischarged() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        long appId = createDraft(doctor, "10002", "idem-dup-draft", "DUP1 待出院提交拦截");
        insertEncounter(989102L, 989202L, 10002L, "IP-DUP-PD-001", "PENDING_DISCHARGE");

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-dup-submit-pd")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("待出院结算")))
                .andExpect(jsonPath("$.message", containsString("IP-DUP-PD-001")))
                .andExpect(jsonPath("$.message", containsString("不能重复收住院")));
        assertThat(applicationStatus(appId)).isEqualTo("DRAFT");

        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = 989102");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-dup-submit-after-discharge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SUBMITTED")));
    }

    @Test
    @DisplayName("已出院患者可新建入院申请")
    void dischargedPatientCanCreateAgain() throws Exception {
        insertEncounter(989103L, 989203L, 10001L, "IP-DUP-OUT-001", "DISCHARGED");
        insertEncounter(989104L, 989204L, 10001L, "IP-DUP-CAN-001", "CANCELLED");
        String doctor = token("2001", RoleCode.RESIDENT);

        long appId = createDraft(doctor, "10001", "idem-dup-after-discharge", "DUP1 出院后再次入院");
        assertThat(applicationStatus(appId)).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("提交后患者已有预住院记录：安置推荐与接收均被拒且不生成第二条住院记录")
    void preAdmissionBlocksRecommendationAndAccept() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        long appId = createDraft(doctor, "10005", "idem-dup-accept-draft", "DUP1 预住院接收拦截");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-dup-accept-submit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        insertEncounter(989105L, 989205L, 10005L, "IP-DUP-PRE-001", "PRE_ADMISSION");
        String nurse = token("2010", RoleCode.HEAD_NURSE);

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/placement-recommendations")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-dup-recommend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("预住院")))
                .andExpect(jsonPath("$.message", containsString("IP-DUP-PRE-001")))
                .andExpect(jsonPath("$.message", containsString("不能重复收住院")));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-dup-accept")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())))
                .andExpect(jsonPath("$.message", containsString("不能重复收住院")));

        assertThat(applicationStatus(appId)).isEqualTo("SUBMITTED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_encounter WHERE application_id = ?", Long.class, appId))
                .isZero();
    }

    @Test
    @DisplayName("另有在院记录时预住院记录正式入院办理被拒")
    void admitBlockedWhenAnotherEncounterInHospital() throws Exception {
        insertEncounter(989106L, 989206L, 10001L, "IP-DUP-PRE-002", "PRE_ADMISSION");
        insertEncounter(989107L, 989207L, 10001L, "IP-DUP-IN-002", "IN_HOSPITAL");
        String nurse = token("2010", RoleCode.HEAD_NURSE);

        mockMvc.perform(post("/api/inpatient/v1/encounters/989106/admit")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-dup-admit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("已在院")))
                .andExpect(jsonPath("$.message", containsString("IP-DUP-IN-002")))
                .andExpect(jsonPath("$.message", containsString("不能重复收住院")));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_encounter WHERE id = 989106", String.class))
                .isEqualTo("PRE_ADMISSION");
    }

    private void insertEncounter(long id, long applicationId, long patientId, String inpatientNo, String status) {
        jdbcTemplate.update("""
                INSERT INTO inpatient_encounter
                    (id, inpatient_no, application_id, patient_id, admitting_department_id,
                     ward_id, bed_id, admission_type, status, severity, version)
                VALUES (?, ?, ?, ?, 1001, ?, ?, 'ELECTIVE', ?, 'STABLE', 0)
                """, id, inpatientNo, applicationId, patientId, WARD_ID, BED_ID, status);
    }

    private long createDraft(String doctor, String patientId, String key, String reason) throws Exception {
        String body = """
                {
                  "patientId": "%s",
                  "sourceType": "INTERNAL",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "%s"
                }
                """.formatted(patientId, reason);
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
    }

    private String applicationStatus(long appId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_application WHERE id = ?", String.class, appId);
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30));
    }
}
