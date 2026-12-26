package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.application.admission.AdmissionModels.AcceptApplicationCommand;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 接收和取消不依赖测试外层事务。写事务中途失败时不能留下孤儿住院记录，也不能只改申请单。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdmissionWriteAtomicityTest {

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

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T2A-ATOMIC%'",
                Long.class
        );
        for (Long id : ids) {
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE application_id = ?", id);
            jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", id);
        }
    }

    @Test
    @DisplayName("A-05 写事务在住院记录插入后失败时回滚，不残留孤儿住院记录，也不污染容器单例")
    void acceptFailureRollsBackEncounterInsert() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long appId = createAndSubmit(doctor, "idem-t2a2-atom-draft", "idem-t2a2-atom-sub");
        AdmissionApplicationService local = localService(failingOnAcceptedUpdate(applicationMapper));

        runAsHeadNurse(() -> assertThatThrownBy(() -> local.accept(
                Long.toString(appId),
                "idem-t2a2-atom-fail",
                new AcceptApplicationCommand(null, null, null)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟申请单更新失败"));

        assertThat(statusOf(appId)).isEqualTo("SUBMITTED");
        assertThat(encounterCount(appId)).isZero();

        long encounterId = accept(nurse, appId, "idem-t2a2-atom-ok");
        assertThat(encounterCount(appId)).isEqualTo(1L);
        assertThat(encounterStatus(encounterId)).isEqualTo("PRE_ADMISSION");
    }

    @Test
    @DisplayName("不同幂等键再次接收已接收申请返回 409/50005，且只有一条住院记录")
    void secondAcceptWithAnotherKeyConflicts() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long appId = createAndSubmit(doctor, "idem-t2a2-dup-draft", "idem-t2a2-dup-sub");
        accept(nurse, appId, "idem-t2a2-dup-acc");

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a2-dup-again")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(statusOf(appId)).isEqualTo("WAIT_BED"); // D-11 未预留床位
        assertThat(encounterCount(appId)).isEqualTo(1L);
    }

    @Test
    @DisplayName("A-07 取消 WAIT_BED 时同步作废预住院；住院记录已不是 PRE_ADMISSION 时整笔回滚")
    void cancelAcceptedIsAtomicWithEncounter() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);

        long cancelledId = createAndSubmit(doctor, "idem-t2a-atom-ok-draft", "idem-t2a-atom-ok-sub");
        long encounterId = accept(nurse, cancelledId, "idem-t2a-atom-ok-acc");
        assertThat(admissionType(encounterId)).isEqualTo("EMERGENCY");
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_application WHERE id = ?", Integer.class, cancelledId);
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + cancelledId + "/cancel")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a-atom-ok-can")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"患者临时放弃住院\", \"version\": " + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CANCELLED")))
                .andExpect(jsonPath("$.data.rejectedAt").doesNotExist())
                .andExpect(jsonPath("$.data.rejectReason").doesNotExist())
                .andExpect(jsonPath("$.data.cancelledAt").isNotEmpty())
                .andExpect(jsonPath("$.data.cancelReason", is("患者临时放弃住院")));
        assertThat(statusOf(cancelledId)).isEqualTo("CANCELLED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT cancel_reason FROM inpatient_application WHERE id = ?", String.class, cancelledId))
                .isEqualTo("患者临时放弃住院");
        assertThat(encounterStatus(encounterId)).isEqualTo("CANCELLED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT close_reason FROM inpatient_encounter WHERE id = ?", String.class, encounterId))
                .isEqualTo("患者临时放弃住院");

        long blockedId = createAndSubmit(doctor, "idem-t2a-atom-block-draft", "idem-t2a-atom-block-sub");
        long blockedEncounter = accept(nurse, blockedId, "idem-t2a-atom-block-acc");
        jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'IN_HOSPITAL' WHERE id = ?", blockedEncounter);
        Integer blockedVersion = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_application WHERE id = ?", Integer.class, blockedId);
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + blockedId + "/cancel")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a-atom-block-can")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"患者已经办入院\", \"version\": " + blockedVersion + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(statusOf(blockedId)).isEqualTo("WAIT_BED");
        assertThat(encounterStatus(blockedEncounter)).isEqualTo("IN_HOSPITAL");
    }

    @Test
    @DisplayName("取消时住院记录不属于该申请则 409/50005，申请与原住院记录都不变")
    void cancelRejectsEncounterOwnedByAnotherApplication() throws Exception {
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long firstId = createAndSubmit(doctor, "idem-t2a2-own-a-draft", "idem-t2a2-own-a-sub");
        long firstEncounter = accept(nurse, firstId, "idem-t2a2-own-a-acc");
        // 两条预住院记录须属不同患者（同患者重复收住院已被拦截）
        long secondId = createAndSubmit(doctor, "idem-t2a2-own-b-draft", "idem-t2a2-own-b-sub", "10005");
        long secondEncounter = accept(nurse, secondId, "idem-t2a2-own-b-acc");
        jdbcTemplate.update(
                "UPDATE inpatient_application SET current_encounter_id = ? WHERE id = ?",
                firstEncounter, secondId);

        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + secondId + "/cancel")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2a2-own-b-can")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"指错住院记录\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        assertThat(statusOf(secondId)).isEqualTo("WAIT_BED");
        assertThat(encounterStatus(firstEncounter)).isEqualTo("PRE_ADMISSION");
        assertThat(encounterStatus(secondEncounter)).isEqualTo("PRE_ADMISSION");
    }

    private AdmissionApplicationService localService(InpatientApplicationMapper applications) {
        return new AdmissionApplicationService(
                applications,
                encounterMapper,
                careLevelMapper,
                roomTypeMapper,
                wardMapper,
                bedMapper,
                staffPort,
                patientPort,
                outpatientPort,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                transactionManager
        );
    }

    private static InpatientApplicationMapper failingOnAcceptedUpdate(InpatientApplicationMapper delegate) {
        return (InpatientApplicationMapper) Proxy.newProxyInstance(
                InpatientApplicationMapper.class.getClassLoader(),
                new Class<?>[]{InpatientApplicationMapper.class},
                (proxy, method, args) -> {
                    if ("updateById".equals(method.getName())
                            && args != null
                            && args.length >= 1
                            && args[0] instanceof InpatientApplicationEntity entity
                            && "WAIT_BED".equals(entity.getStatus())) { // D-11 无床接收落 WAIT_BED
                        throw new IllegalStateException("模拟申请单更新失败");
                    }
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
        );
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

    private long createAndSubmit(String doctor, String createKey, String submitKey) throws Exception {
        return createAndSubmit(doctor, createKey, submitKey, "10002");
    }

    private long createAndSubmit(String doctor, String createKey, String submitKey, String patientId) throws Exception {
        String body = """
                {
                  "patientId": "%s",
                  "sourceType": "EMERGENCY",
                  "targetDepartmentId": "1001",
                  "applicantDepartmentId": "1001",
                  "admissionReason": "T2A-ATOMIC 急诊收治原子性",
                  "severity": "SERIOUS"
                }
                """.formatted(patientId);
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", createKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        long appId = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", submitKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": 0}"))
                .andExpect(status().isOk());
        return appId;
    }

    private long accept(String nurse, long appId, String key) throws Exception {
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + appId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data");
        assertThat(data.path("inpatientNo").asText()).startsWith("IP");
        assertThat(data.path("encounterStatus").asText()).isEqualTo("PRE_ADMISSION");
        return Long.parseLong(data.path("encounterId").asText());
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

    private String encounterStatus(long encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_encounter WHERE id = ?", String.class, encounterId);
    }

    private String admissionType(long encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT admission_type FROM inpatient_encounter WHERE id = ?", String.class, encounterId);
    }

    private Long encounterCount(long appId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_encounter WHERE application_id = ?", Long.class, appId);
    }
}
