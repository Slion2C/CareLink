package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.application.admission.AdmissionModels.AcceptApplicationCommand;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A-05 病区与意向床位校验。夹具使用独立主键，测完删除。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdmissionPlacementTest {

    private static final long AVAILABLE_BED = 94001L;
    private static final long SECOND_WARD_BED = 94008L;

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private InpatientApplicationMapper applicationMapper;
    @Autowired private InpatientEncounterMapper encounterMapper;
    @Autowired private CareLevelMapper careLevelMapper;
    @Autowired private RoomTypeMapper roomTypeMapper;
    @Autowired private WardMapper wardMapper;
    @Autowired private BedMapper bedMapper;
    @Autowired private StaffPort staffPort;
    @Autowired private PatientPort patientPort;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeEach
    void fixtures() {
        cleanup();
        jdbcTemplate.update("""
                INSERT INTO room_type (id, type_code, type_name, bed_count, daily_fee, status, sort_no, version)
                VALUES (91001, 'RT-T2A2', '单测', 1, 0, 'ACTIVE', 0, 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, version)
                VALUES (92001, 'W-T2A2', '心内一', 1001, 'MIXED', 0, 'ACTIVE', 0, 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, version)
                VALUES (92002, 'W-T2A2-B', '其他科', 1002, 'MIXED', 0, 'ACTIVE', 0, 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, version)
                VALUES (92003, 'W-T2A2-OFF', '停用', 1001, 'MIXED', 0, 'INACTIVE', 0, 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO ward (id, ward_code, ward_name, department_id, gender_policy, isolation_supported, status, sort_no, version)
                VALUES (92004, 'W-T2A2-C', '心内二', 1001, 'MIXED', 0, 'ACTIVE', 0, 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, version)
                VALUES (93001, 92001, '101', 91001, 'MIXED', 'NONE', 'ACTIVE', 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, version)
                VALUES (93002, 92002, '201', 91001, 'MIXED', 'NONE', 'ACTIVE', 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, version)
                VALUES (93003, 92003, '301', 91001, 'MIXED', 'NONE', 'ACTIVE', 0)
                """);
        jdbcTemplate.update("""
                INSERT INTO room (id, ward_id, room_no, room_type_id, gender_restriction, isolation_level, status, version)
                VALUES (93004, 92004, '401', 91001, 'MIXED', 'NONE', 'ACTIVE', 0)
                """);
        insertBed(94001L, 92001L, 93001L, "A1", "AVAILABLE");
        insertBed(94002L, 92001L, 93001L, "A2", "DISABLED");
        insertBed(94003L, 92001L, 93001L, "A3", "MAINTENANCE");
        insertBed(94004L, 92001L, 93001L, "A4", "OCCUPIED");
        insertBed(94005L, 92001L, 93001L, "A5", "CLEANING");
        insertBed(94006L, 92001L, 93001L, "A6", "RESERVED");
        insertBed(94007L, 92002L, 93002L, "B1", "AVAILABLE");
        insertBed(94008L, 92004L, 93004L, "C1", "AVAILABLE");
        insertBed(94009L, 92003L, 93003L, "D1", "AVAILABLE");
        insertBed(94010L, 92999L, 93001L, "Z9", "AVAILABLE");
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        var ids = jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T2A2-PLACE%'",
                Long.class
        );
        for (Long id : ids) {
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE application_id = ?", id);
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", id);
        }
        jdbcTemplate.update("DELETE FROM bed WHERE id BETWEEN 94001 AND 94010");
        jdbcTemplate.update("DELETE FROM room WHERE id BETWEEN 93001 AND 93004");
        jdbcTemplate.update("DELETE FROM ward WHERE id BETWEEN 92001 AND 92004");
        jdbcTemplate.update("DELETE FROM room_type WHERE id = 91001");
    }

    @Test
    @DisplayName("只传意向床位时住院记录取床位病区，不写床位、不锁床")
    void preferredBedAloneFillsWardWithoutLockingBed() throws Exception {
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long appId = submitted("idem-t2a2-bed-only");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a2-bed-only-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preferredBedId\": \"94001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("WAIT_BED")));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE application_id = ?", Long.class, appId))
                .isEqualTo(92001L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT bed_id FROM inpatient_encounter WHERE application_id = ?", Long.class, appId))
                .isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, AVAILABLE_BED))
                .isEqualTo("AVAILABLE");
    }

    @Test
    @DisplayName("病区与床位同属拟收治科室时可以接收")
    void matchingWardAndBedAreAccepted() throws Exception {
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long appId = submitted("idem-t2a2-both");
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a2-both-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"92001\", \"preferredBedId\": \"94001\"}"))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ward_id FROM inpatient_encounter WHERE application_id = ?", Long.class, appId))
                .isEqualTo(92001L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT bed_id FROM inpatient_encounter WHERE application_id = ?", Long.class, appId))
                .isNull();
    }

    @Test
    @DisplayName("停用、维修、清洁、占用、预留床位都返回 409/50005")
    void unavailableBedsAreRejected() throws Exception {
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long appId = submitted("idem-t2a2-unavail");
        long[] beds = {94002L, 94003L, 94005L, 94004L, 94006L};
        for (int i = 0; i < beds.length; i++) {
            mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                            .header("Authorization", nurse)
                            .header("Idempotency-Key", "idem-t2a2-unavail-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"preferredBedId\": \"" + beds[i] + "\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        }
        assertThat(statusOf(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
    }

    @Test
    @DisplayName("跨科室病区、跨科室床位、病区与床位不匹配、停用病区均拒绝")
    void crossDepartmentAndMismatchAreRejected() throws Exception {
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        expectConflict(nurse, submitted("idem-t2a2-xward"), "idem-t2a2-xward-acc",
                "{\"targetWardId\": \"92002\"}");
        expectConflict(nurse, submitted("idem-t2a2-xbed"), "idem-t2a2-xbed-acc",
                "{\"preferredBedId\": \"94007\"}");
        expectConflict(nurse, submitted("idem-t2a2-mix"), "idem-t2a2-mix-acc",
                "{\"targetWardId\": \"92001\", \"preferredBedId\": \"" + SECOND_WARD_BED + "\"}");
        expectConflict(nurse, submitted("idem-t2a2-offward"), "idem-t2a2-offward-acc",
                "{\"targetWardId\": \"92003\"}");
        expectConflict(nurse, submitted("idem-t2a2-offbed"), "idem-t2a2-offbed-acc",
                "{\"preferredBedId\": \"94009\"}");
        expectConflict(nurse, submitted("idem-t2a2-noward"), "idem-t2a2-noward-acc",
                "{\"preferredBedId\": \"94010\"}");
    }

    @Test
    @DisplayName("不存在的病区或不存在的意向床位返回 404/50004")
    void missingWardOrBedIsNotFound() throws Exception {
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + submitted("idem-t2a2-missw") + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a2-missw-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\": \"92999\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + submitted("idem-t2a2-missb") + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a2-missb-acc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preferredBedId\": \"94999\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));
    }

    @Test
    @DisplayName("前置校验通过后床位被占用，写事务内复核返回 409 并回滚住院记录")
    void bedOccupiedAfterPrecheckRollsBack() throws Exception {
        long appId = submitted("idem-t2a2-race");
        AtomicInteger reads = new AtomicInteger();
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        BedMapper racing = (BedMapper) Proxy.newProxyInstance(
                BedMapper.class.getClassLoader(),
                new Class<?>[]{BedMapper.class},
                (proxy, method, args) -> {
                    Object result = invoke(bedMapper, method, args);
                    if ("selectById".equals(method.getName())
                            && result instanceof BedEntity bed
                            && Long.valueOf(AVAILABLE_BED).equals(bed.getId())
                            && reads.incrementAndGet() == 1) {
                        requiresNew.executeWithoutResult(status -> jdbcTemplate.update(
                                "UPDATE bed SET status = 'OCCUPIED' WHERE id = ?", AVAILABLE_BED));
                    }
                    return result;
                }
        );
        AdmissionApplicationService local = new AdmissionApplicationService(
                applicationMapper, encounterMapper, careLevelMapper, roomTypeMapper, wardMapper, racing,
                staffPort, patientPort, outpatientPort, idempotencyGuard, objectMapper, sqlSession, clock,
                transactionManager);

        runAsHeadNurse(() -> assertThatThrownBy(() -> local.accept(
                Long.toString(appId),
                "idem-t2a2-race-acc",
                new AcceptApplicationCommand(null, Long.toString(AVAILABLE_BED), null)
        )).isInstanceOf(DomainExceptions.StateConflictException.class));

        assertThat(reads.get()).isGreaterThanOrEqualTo(2);
        assertThat(statusOf(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, AVAILABLE_BED))
                .isEqualTo("OCCUPIED");
    }

    private void expectConflict(String nurse, long appId, String key, String body) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(statusOf(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();
    }

    private void insertBed(long id, long wardId, long roomId, String bedNo, String status) {
        jdbcTemplate.update("""
                INSERT INTO bed (id, ward_id, room_id, bed_no, bed_type, status, is_added_bed, is_locked, version)
                VALUES (?, ?, ?, ?, 'STANDARD', ?, 0, 0, 0)
                """, id, wardId, roomId, bedNo, status);
    }

    private long submitted(String key) throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        String body = """
                {
                  "patientId": "10002",
                  "sourceType": "EMERGENCY",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "T2A2-PLACE 床位校验"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        long appId = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", key + "-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        return appId;
    }

    private static Object invoke(Object delegate, java.lang.reflect.Method method, Object[] args) throws Throwable {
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

    private void runAsHeadNurse(Runnable action) {
        AuthenticatedActor actor = new AuthenticatedActor(
                "2010", "head_nurse", Set.of(RoleCode.HEAD_NURSE), Set.of("W01"), "1001", "JWT");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String token(String userId, RoleCode role) {
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private String statusOf(long appId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_application WHERE id = ?", String.class, appId);
    }

    private Long encounterCount(long appId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_encounter WHERE application_id = ?", Long.class, appId);
    }
}
