package com.carelink.inpatient.application.allergy;

import com.carelink.inpatient.domain.exception.ErrorCode;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AllergyRegressionTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<Long> patientIdsToClean = new ArrayList<>();
    private final List<Long> encounterIds = new ArrayList<>();
    private final List<Long> applicationIds = new ArrayList<>();
    private final List<Long> wardIds = new ArrayList<>();
    private final List<Long> roomTypeIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long encId : encounterIds) {
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM order_execution_plan WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM order_item WHERE order_id IN (SELECT id FROM inpatient_order WHERE encounter_id = ?)", encId);
            jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encId);
        }
        for (Long appId : applicationIds) {
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", appId);
        }
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        for (Long rtId : roomTypeIds) {
            jdbcTemplate.update("DELETE FROM room_type WHERE id = ?", rtId);
        }
        for (Long pid : patientIdsToClean) {
            jdbcTemplate.update("DELETE FROM allergy_event WHERE patient_id = ?", pid);
            jdbcTemplate.update("DELETE FROM patient_allergy WHERE patient_id = ?", pid);
            jdbcTemplate.update("DELETE FROM allergy_profile WHERE patient_id = ?", pid);
        }
        encounterIds.clear();
        applicationIds.clear();
        wardIds.clear();
        roomTypeIds.clear();
        patientIdsToClean.clear();
    }

    @Test
    @DisplayName("过敏档案过期修改不覆盖最新反应记录，也不追加审计事件")
    void staleAllergyUpdateLeavesHistoryIntact() throws Exception {
        patientIdsToClean.add(10001L);
        String patient = bearer(actor("10001", RoleCode.PATIENT, Set.of(), null));
        String url = "/api/inpatient/v1/patients/10001/allergies";
        String key = "allergy-edit-" + System.nanoTime();
        MvcResult created = mockMvc.perform(post(url).header("Authorization", patient)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"allergyType":"FOOD","allergenName":"花生","reaction":"皮疹","severity":"MILD"}
                                """))
                .andExpect(status().isCreated()).andReturn();
        JsonNode data = objectMapper.readTree(created.getResponse().getContentAsString()).path("data");
        long id = data.path("allergyId").asLong();
        int version = data.path("version").asInt();
        mockMvc.perform(patch(url + "/" + id).header("Authorization", patient)
                        .header("Idempotency-Key", key + "-ok").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + ",\"reaction\":\"全身皮疹\"}"))
                .andExpect(status().isOk());
        String events = "SELECT COUNT(*) FROM allergy_event WHERE patient_id = 10001";
        Integer before = jdbcTemplate.queryForObject(events, Integer.class);
        mockMvc.perform(patch(url + "/" + id).header("Authorization", patient)
                        .header("Idempotency-Key", key + "-stale").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + ",\"reaction\":\"局部皮疹\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code", is(50007)));
        assertThat(jdbcTemplate.queryForObject(events, Integer.class)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT reaction FROM patient_allergy WHERE id = ?",
                String.class, id)).isEqualTo("全身皮疹");
        assertThat(jdbcTemplate.queryForObject("SELECT version FROM allergy_profile WHERE patient_id = 10001",
                Integer.class)).isEqualTo(version + 1);
    }

    @Test
    @DisplayName("PATIENT 角色及伪造 wards/departmentId 令牌访问既有工作人员接口全部 403/50003")
    void patientRoleDeniedAcrossStaffEndpointsEvenWithForgedClaims() throws Exception {
        AuthenticatedActor forged = new AuthenticatedActor(
                "10001", "patient", Set.of(RoleCode.PATIENT), Set.of("W01"), "1001", "JWT");
        assertThat(forged.isStaff()).isFalse();
        assertThat(forged.canAccessWard("W01")).isFalse();
        String token = bearer(forged);

        List<String> endpoints = List.of(
                "/api/inpatient/v1/encounters",
                "/api/inpatient/v1/encounters/1",
                "/api/inpatient/v1/encounters/1/emr-records",
                "/api/inpatient/v1/emr-records/1",
                "/api/inpatient/v1/admission-applications",
                "/api/inpatient/v1/encounters/1/orders",
                "/api/inpatient/v1/orders/1",
                "/api/inpatient/v1/config/rag-docs",
                "/api/inpatient/v1/config/rag-skills",
                "/api/inpatient/v1/config/room-types",
                "/api/inpatient/v1/config/wards/1/floor-layouts",
                "/api/inpatient/v1/wards",
                "/api/inpatient/v1/wards/1/beds"
        );
        for (String path : endpoints) {
            mockMvc.perform(get(path).header("Authorization", token))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
    }

    @Test
    @DisplayName("COM-18 HTTP 路径外部失败返回 424/50010，非数字 patientId 返回 400/50001")
    void patientCom18ExternalFailureAndNonNumericPatientId() throws Exception {
        String failing = bearer(new AuthenticatedActor(
                "10004", "patient", Set.of(RoleCode.PATIENT), Set.of(), null, "JWT"));
        mockMvc.perform(get("/api/inpatient/v1/patients/10004/allergies")
                        .header("Authorization", failing))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));

        String self = bearer(new AuthenticatedActor(
                "10001", "patient", Set.of(RoleCode.PATIENT), Set.of(), null, "JWT"));
        mockMvc.perform(get("/api/inpatient/v1/patients/abc/allergies")
                        .header("Authorization", self))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
    }

    @Test
    @DisplayName("并发首次自报过敏建档串行版本 1→2，无 500 且审计事件无缺失")
    void concurrentFirstCreateSerializesVersionsAndAuditEvents() throws Exception {
        long patientId = 10002L;
        patientIdsToClean.add(patientId);
        String token = bearer(new AuthenticatedActor(
                "10002", "patient", Set.of(RoleCode.PATIENT), Set.of(), null, "JWT"));
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            List<String> bodies = List.of(
                    "{\"allergyType\":\"DRUG\",\"allergenName\":\"青霉素\",\"reaction\":\"皮疹\",\"severity\":\"MODERATE\"}",
                    "{\"allergyType\":\"FOOD\",\"allergenName\":\"海鲜\",\"reaction\":\"荨麻疹\",\"severity\":\"MILD\"}"
            );
            for (int i = 0; i < 2; i++) {
                final int index = i;
                Callable<MvcResult> task = () -> {
                    barrier.await();
                    return mockMvc.perform(post("/api/inpatient/v1/patients/10002/allergies")
                                    .header("Authorization", token)
                                    .header("Idempotency-Key", "idem-w7r-conc-" + index)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(bodies.get(index)))
                            .andReturn();
                };
                futures.add(pool.submit(task));
            }
            List<Integer> versions = new ArrayList<>();
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get();
                assertThat(result.getResponse().getStatus()).isEqualTo(201);
                JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
                versions.add(data.path("version").asInt());
            }
            assertThat(versions).containsExactlyInAnyOrder(1, 2);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM patient_allergy WHERE patient_id = ?", Long.class, patientId)).isEqualTo(2L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM allergy_event WHERE patient_id = ?", Long.class, patientId)).isEqualTo(2L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT version FROM allergy_profile WHERE patient_id = ?", Integer.class, patientId)).isEqualTo(2);
    }

    @Test
    @DisplayName("ALG-02/03/04 幂等重放、同键异体与同键非法异体均返回 50008")
    void idempotencyReplayConflictAndInvalidVariant() throws Exception {
        long patientId = 10001L;
        patientIdsToClean.add(patientId);
        String admin = bearer(actor("9001", RoleCode.ADMIN, Set.of(), "1001"));
        String doctor = bearer(actor("2001", RoleCode.ATTENDING, Set.of("W01"), "1001"));
        String headNurse = bearer(actor("2010", RoleCode.HEAD_NURSE, Set.of("W01"), "1001"));
        String patient = bearer(actor("10001", RoleCode.PATIENT, Set.of(), null));
        Setup setup = setupEncounter(admin, doctor, headNurse, "10001", "R2IDEM");

        String createBody = "{\"allergyType\":\"DRUG\",\"allergenName\":\"青霉素\",\"reaction\":\"皮疹\",\"severity\":\"MODERATE\"}";
        String createOther = "{\"allergyType\":\"FOOD\",\"allergenName\":\"花生\",\"reaction\":\"水肿\",\"severity\":\"SEVERE\"}";
        String createInvalid = "{\"allergyType\":\"BAD\",\"allergenName\":\"未知\",\"reaction\":\"皮疹\",\"severity\":\"MODERATE\"}";
        MvcResult firstCreate = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode firstCreateData = objectMapper.readTree(firstCreate.getResponse().getContentAsString()).path("data");
        String firstAllergyId = firstCreateData.path("allergyId").asText();
        mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.allergyId", is(firstAllergyId)))
                .andExpect(jsonPath("$.data.version", is(1)));
        mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOther))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createInvalid))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        String doctorCreate = """
                {"allergyType":"DRUG","allergenName":"磺胺","reaction":"皮疹","severity":"MODERATE",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(setup.encounterId());
        MvcResult secondCreate = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-a2-doctor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(doctorCreate))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode secondData = objectMapper.readTree(secondCreate.getResponse().getContentAsString()).path("data");
        String reviewId = secondData.path("allergyId").asText();
        int reviewVersion = secondData.path("version").asInt();

        String reviewBody = """
                {"version":%d,"decision":"CONFIRMED","allergyId":"%s",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(reviewVersion, reviewId, setup.encounterId());
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-a3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reviewBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is(3)))
                .andExpect(jsonPath("$.data.status", is("CONFIRMED")));
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-a3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reviewBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is(3)))
                .andExpect(jsonPath("$.data.status", is("CONFIRMED")));
        String reviewOther = """
                {"version":%d,"decision":"EXCLUDED","allergyId":"%s",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(reviewVersion, reviewId, setup.encounterId());
        String reviewInvalid = """
                {"version":%d,"decision":"BAD","allergyId":"%s",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(reviewVersion, reviewId, setup.encounterId());
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-a3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reviewOther))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-a3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reviewInvalid))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        MvcResult thirdCreate = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a2-third")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"allergyType\":\"FOOD\",\"allergenName\":\"海鲜\",\"reaction\":\"荨麻疹\",\"severity\":\"MILD\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode thirdData = objectMapper.readTree(thirdCreate.getResponse().getContentAsString()).path("data");
        String updateId = thirdData.path("allergyId").asText();
        int updateVersion = thirdData.path("version").asInt();
        String updateBody = """
                {"version":%d,"reaction":"全身皮疹"}
                """.formatted(updateVersion);
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + updateId)
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a4")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is(updateVersion + 1)));
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + updateId)
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a4")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is(updateVersion + 1)));
        String updateOther = """
                {"version":%d,"reaction":"喉头水肿"}
                """.formatted(updateVersion);
        String updateInvalid = """
                {"version":%d,"severity":"BAD"}
                """.formatted(updateVersion);
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + updateId)
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a4")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateOther))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + updateId)
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-w7r-a4")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateInvalid))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("ALG-04 授权医护修改待核项正向；跨病区/跨科室拒绝；INPATIENT_APPLICATION 本地申请归属校验")
    void staffAlg04AndInpatientApplicationAccessChecks() throws Exception {
        long patientId = 10001L;
        patientIdsToClean.add(patientId);
        String admin = bearer(actor("9001", RoleCode.ADMIN, Set.of(), "1001"));
        String doctor = bearer(actor("2001", RoleCode.ATTENDING, Set.of("W01"), "1001"));
        String headNurse = bearer(actor("2010", RoleCode.HEAD_NURSE, Set.of("W01"), "1001"));
        String nurse = bearer(actor("2011", RoleCode.NURSE, Set.of("W01"), "1001"));
        String otherDoctor = bearer(actor("2002", RoleCode.ATTENDING, Set.of("W99"), "9999"));
        String otherNurse = bearer(actor("2012", RoleCode.NURSE, Set.of("W99"), "9999"));
        String qc = bearer(actor("90007", RoleCode.QC_OFFICER, Set.of(), "1001"));
        Setup setup = setupEncounter(admin, doctor, headNurse, "10001", "R2STAFF");

        String nurseCreate = """
                {"allergyType":"FOOD","allergenName":"花生","reaction":"喉头水肿","severity":"SEVERE",
                 "purpose":"NURSING","encounterId":"%s"}
                """.formatted(setup.encounterId());
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-w7r-staff-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(nurseCreate))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode createdData = objectMapper.readTree(created.getResponse().getContentAsString()).path("data");
        String allergyId = createdData.path("allergyId").asText();
        int version = createdData.path("version").asInt();

        String doctorUpdate = """
                {"version":%d,"reaction":"喉头水肿伴呼吸困难",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(version, setup.encounterId());
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + allergyId)
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-staff-upd")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(doctorUpdate))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is(version + 1)))
                .andExpect(jsonPath("$.data.items[0].reaction", is("喉头水肿伴呼吸困难")));

        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", otherDoctor)
                        .param("purpose", "INPATIENT_RECORD")
                        .param("encounterId", setup.encounterId()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        String otherUpdate = """
                {"version":%d,"reaction":"越权修改",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(version + 1, setup.encounterId());
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/" + allergyId)
                        .header("Authorization", otherDoctor)
                        .header("Idempotency-Key", "idem-w7r-staff-forbid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(otherUpdate))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 重复住院拦截：新建申请前先关闭既有住院记录。
        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = ?",
                Long.parseLong(setup.encounterId()));
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-app")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"10001","sourceType":"INTERNAL","targetDepartmentId":"1001",
                                 "applicantDepartmentId":"1001","admissionReason":"W7R-APP"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(application.getResponse().getContentAsString())
                .path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .param("purpose", "INPATIENT_APPLICATION")
                        .param("applicationId", appId))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", qc)
                        .param("purpose", "INPATIENT_APPLICATION")
                        .param("applicationId", appId))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", otherDoctor)
                        .param("purpose", "INPATIENT_APPLICATION")
                        .param("applicationId", appId))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", otherNurse)
                        .param("purpose", "INPATIENT_APPLICATION")
                        .param("applicationId", appId))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/patients/10002/allergies")
                        .header("Authorization", doctor)
                        .param("purpose", "INPATIENT_APPLICATION")
                        .param("applicationId", appId))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("CONFIRMED + PENDING 混合档案：SBAR 标注待核，仅待核保持过敏史未知（待核：...），D-07 仍保守拦截")
    void mixedAllergyHandoverAndOrderSafety() throws Exception {
        long patientId = 10001L;
        patientIdsToClean.add(patientId);
        String admin = bearer(actor("9001", RoleCode.ADMIN, Set.of(), "1001"));
        String doctor = bearer(actor("2001", RoleCode.ATTENDING, Set.of("W01"), "1001"));
        String headNurse = bearer(actor("2010", RoleCode.HEAD_NURSE, Set.of("W01"), "1001"));
        String nurse = bearer(actor("2011", RoleCode.NURSE, Set.of("W01"), "1001"));
        String handoverReader = bearer(actor("90007", RoleCode.QC_OFFICER, Set.of(), "1001"));
        Setup mixed = setupEncounter(admin, doctor, headNurse, "10001", "R2MIX");

        String addAmox = """
                {"allergyType":"DRUG","allergenName":"阿莫西林","reaction":"荨麻疹","severity":"MODERATE",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(mixed.encounterId());
        MvcResult amoxRes = mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-mix-amox")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addAmox))
                .andExpect(status().isCreated())
                .andReturn();
        String amoxId = objectMapper.readTree(amoxRes.getResponse().getContentAsString())
                .path("data").path("allergyId").asText();
        String confirmBody = """
                {"version":1,"decision":"CONFIRMED","allergyId":"%s",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(amoxId, mixed.encounterId());
        mockMvc.perform(patch("/api/inpatient/v1/patients/10001/allergies/review")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-mix-confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody))
                .andExpect(status().isOk());
        String addSeafood = """
                {"allergyType":"FOOD","allergenName":"海鲜","reaction":"皮疹","severity":"MILD",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(mixed.encounterId());
        mockMvc.perform(post("/api/inpatient/v1/patients/10001/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-mix-pending")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addSeafood))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.allergyStatus", is("HAS_ALLERGY")));

        mockMvc.perform(get("/api/inpatient/v1/wards/" + mixed.wardId() + "/handover-report")
                        .header("Authorization", handoverReader)
                        .param("shiftCode", "DAY")
                        .param("date", "2026-12-21"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].situation", containsString("有过敏史：")))
                .andExpect(jsonPath("$.data.items[0].situation", containsString("阿莫西林")))
                .andExpect(jsonPath("$.data.items[0].situation", containsString("待核：海鲜")));

        // 第二例：仅有 PENDING 待核项时保持“过敏史未知（待核：...）”
        patientIdsToClean.add(10002L);
        Setup pendingOnly = setupEncounter(admin, doctor, headNurse, "10002", "R2PENDH");
        String addPeanut = """
                {"allergyType":"FOOD","allergenName":"花生","reaction":"水肿","severity":"SEVERE",
                 "purpose":"INPATIENT_RECORD","encounterId":"%s"}
                """.formatted(pendingOnly.encounterId());
        mockMvc.perform(post("/api/inpatient/v1/patients/10002/allergies")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-pendonly")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addPeanut))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.allergyStatus", is("UNKNOWN")));
        mockMvc.perform(get("/api/inpatient/v1/wards/" + pendingOnly.wardId() + "/handover-report")
                        .header("Authorization", handoverReader)
                        .param("shiftCode", "DAY")
                        .param("date", "2026-12-21"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].situation", containsString("过敏史未知（待核：")))
                .andExpect(jsonPath("$.data.items[0].situation", containsString("花生")));

        // D-15 提交预检保守拦截：已确认阿莫西林 + 待核海鲜混合档案下，提交阿莫西林医嘱即被 409/50005 阻断
        String orderBody = """
                {"orderType":"STAT","source":"MANUAL","startTime":"2026-12-21T02:00:00Z",
                 "items":[{"itemType":"DRUG","itemCode":"DRUG-AMOX","itemName":"阿莫西林胶囊",
                           "quantity":1,"unitPrice":18.00}]}
                """;
        MvcResult orderRes = mockMvc.perform(post("/api/inpatient/v1/encounters/" + mixed.encounterId() + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-mix-order")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(orderRes.getResponse().getContentAsString())
                .path("data").path("orderId").asText();
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-mix-submit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    private String bearer(AuthenticatedActor actor) {
        return "Bearer " + jwtTokenService.issueToken(actor, Duration.ofMinutes(30));
    }

    private static AuthenticatedActor actor(String userId, RoleCode role, Set<String> wards, String departmentId) {
        return new AuthenticatedActor(
                userId, role.name().toLowerCase(), Set.of(role), wards, departmentId, "JWT");
    }

    private record Setup(String encounterId, String applicationId, String wardId) {
    }

    private Setup setupEncounter(String admin, String doctor, String headNurse, String patientId, String tag)
            throws Exception {
        String unique = tag + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
        MvcResult rtRes = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-w7r-rt-" + unique)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"typeCode\":\"RT_W7R_" + unique + "\",\"typeName\":\"单人间\",\"bedCount\":1,\"dailyFee\":100.00,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(rtRes.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        roomTypeIds.add(Long.parseLong(roomTypeId));

        MvcResult wardRes = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-w7r-ward-" + unique)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"wardCode\":\"W-W7R-" + unique + "\",\"wardName\":\"回归病区\",\"departmentId\":\"1001\",\"genderPolicy\":\"MIXED\",\"isolationSupported\":false,\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(wardRes.getResponse().getContentAsString()).path("data").path("wardId").asText();
        wardIds.add(Long.parseLong(wardId));

        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-w7r-lay-" + unique)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rooms\":[{\"roomNo\":\"702\",\"roomTypeId\":\"" + roomTypeId + "\",\"floorNo\":\"7F\",\"genderRestriction\":\"MIXED\",\"isolationLevel\":\"NONE\",\"beds\":[{\"bedCode\":\"702-01\",\"bedType\":\"STANDARD\",\"status\":\"AVAILABLE\"}]}]}"))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = '702-01'", Long.class, Long.parseLong(wardId));

        MvcResult appRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-app-" + unique)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientId\":\"" + patientId + "\",\"sourceType\":\"INTERNAL\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"W7R-REG-" + unique + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String appId = objectMapper.readTree(appRes.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        applicationIds.add(Long.parseLong(appId));

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-w7r-sub-" + unique)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());

        MvcResult accRes = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-w7r-acc-" + unique)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accRes.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        encounterIds.add(Long.parseLong(encounterId));

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-w7r-admit-" + unique)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return new Setup(encounterId, appId, wardId);
    }
}
