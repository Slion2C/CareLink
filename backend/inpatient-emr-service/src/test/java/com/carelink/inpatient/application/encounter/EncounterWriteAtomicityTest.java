package com.carelink.inpatient.application.encounter;

import com.carelink.inpatient.application.encounter.EncounterModels.AdmitEncounterRequest;
import com.carelink.inpatient.application.encounter.EncounterModels.TransferEncounterRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.config.BedProperties;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.AiRecommendationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B-03、B-04 和重发住院号不靠测试外层事务。写到一半失败时整笔回滚，随后真实接口仍可成功。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EncounterWriteAtomicityTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private InpatientEncounterRepository encounterRepository;
    @Autowired private InpatientApplicationMapper applicationMapper;
    @Autowired private BedRepository bedRepository;
    @Autowired private BedAssignmentMapper assignmentMapper;
    @Autowired private DoctorAssignmentMapper doctorMapper;
    @Autowired private WardRepository wardRepository;
    @Autowired private RoomMapper roomMapper;
    @Autowired private CareLevelMapper careLevelMapper;
    @Autowired private StaffPort staffPort;
    @Autowired private PatientPort patientPort;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private BedProperties bedProperties;
    @Autowired private AiRecommendationMapper recommendationMapper;

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T2C-ATOMIC%'",
                Long.class
        ).forEach(this::deleteApplicationTree);
        jdbcTemplate.queryForList(
                "SELECT id FROM ward WHERE ward_code LIKE 'T2C-%'",
                Long.class
        ).forEach(wardId -> {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        });
        jdbcTemplate.update("DELETE FROM care_level WHERE level_code LIKE 'T2CCL%'");
        jdbcTemplate.update("DELETE FROM room_type WHERE type_code LIKE 'T2CRT%'");
    }

    @Test
    @DisplayName("B-03 入院写到住院记录更新时失败会回滚床位和医生分配，随后真实入院成功")
    void admitRollsBackPartialWritesThenRealAdmitWorks() throws Exception {
        Prepared prepared = prepare("A");
        EncounterCommandService local = service(throwingUpdate(encounterRepository, "模拟入院写入失败"), bedRepository);
        runAsHeadNurse(() -> assertThatThrownBy(() -> local.admit(
                Long.toString(prepared.encounterId),
                "idem-t2c-admit-fail",
                new AdmitEncounterRequest(null, "3003", "3001", prepared.careLevelId, null, null)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟入院写入失败"));

        assertThat(encounterStatus(prepared.encounterId)).isEqualTo("PRE_ADMISSION");
        assertThat(bedStatus(prepared.bed1Id)).isEqualTo("RESERVED");
        assertThat(applicationStatus(prepared.applicationId)).isEqualTo("ACCEPTED");
        assertThat(doctorCount(prepared.encounterId)).isZero();

        String nurse = token("2010", RoleCode.HEAD_NURSE);
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + prepared.encounterId + "/admit")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-admit-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"attendingDoctorId":"3003","residentDoctorId":"3001","careLevelId":"%s"}
                                """.formatted(prepared.careLevelId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("IN_HOSPITAL")))
                .andExpect(jsonPath("$.data.bedId", is(Long.toString(prepared.bed1Id))));
        assertThat(bedStatus(prepared.bed1Id)).isEqualTo("OCCUPIED");
        assertThat(applicationStatus(prepared.applicationId)).isEqualTo("ADMITTED");
        assertThat(doctorCount(prepared.encounterId)).isEqualTo(2L);
    }

    @Test
    @DisplayName("B-03 床位乐观锁 0 行返回 50006 并回滚，版本 0 行返回 50007 并回滚")
    void admitConflictsLeaveNoPartialWrite() throws Exception {
        Prepared bedConflict = prepare("B");
        EncounterCommandService bedLocal = service(encounterRepository, zeroBedUpdate(bedRepository));
        runAsHeadNurse(() -> assertThatThrownBy(() -> bedLocal.admit(
                Long.toString(bedConflict.encounterId),
                "idem-t2c-admit-bed",
                new AdmitEncounterRequest(null, "3003", null, bedConflict.careLevelId, null, null)
        )).isInstanceOf(DomainExceptions.ConcurrencyConflictException.class)
                .extracting(ex -> ((DomainExceptions.ConcurrencyConflictException) ex).getErrorCode())
                .isEqualTo(ErrorCode.BED_CONFLICT));
        assertThat(encounterStatus(bedConflict.encounterId)).isEqualTo("PRE_ADMISSION");
        assertThat(bedStatus(bedConflict.bed1Id)).isEqualTo("RESERVED");

        Prepared versionConflict = prepare("C");
        EncounterCommandService versionLocal = service(zeroUpdate(encounterRepository), bedRepository);
        runAsHeadNurse(() -> assertThatThrownBy(() -> versionLocal.admit(
                Long.toString(versionConflict.encounterId),
                "idem-t2c-admit-ver",
                new AdmitEncounterRequest(null, null, null, null, null, null)
        )).isInstanceOf(DomainExceptions.ConcurrencyConflictException.class)
                .extracting(ex -> ((DomainExceptions.ConcurrencyConflictException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VERSION_CONFLICT));
        assertThat(encounterStatus(versionConflict.encounterId)).isEqualTo("PRE_ADMISSION");
        assertThat(bedStatus(versionConflict.bed1Id)).isEqualTo("RESERVED");
        assertThat(doctorCount(versionConflict.encounterId)).isZero();
    }

    @Test
    @DisplayName("B-04 转床写到住院记录更新时失败会恢复原床，错误版本 50007，随后真实转床成功")
    void transferRollsBackThenRealTransferWorks() throws Exception {
        Prepared prepared = prepare("D");
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        long version = admit(nurse, prepared, "idem-t2c-xfer-admit");
        EncounterCommandService local = service(throwingUpdate(encounterRepository, "模拟转床写入失败"), bedRepository);
        runAsHeadNurse(() -> assertThatThrownBy(() -> local.transfer(
                Long.toString(prepared.encounterId),
                "idem-t2c-xfer-fail",
                new TransferEncounterRequest(null, prepared.wardId, null, Long.toString(prepared.bed2Id), "模拟失败", version, null, null)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟转床写入失败"));
        assertThat(bedStatus(prepared.bed1Id)).isEqualTo("OCCUPIED");
        assertThat(bedStatus(prepared.bed2Id)).isEqualTo("AVAILABLE");
        assertThat(encounterBed(prepared.encounterId)).isEqualTo(prepared.bed1Id);

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + prepared.encounterId + "/transfer")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-xfer-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetBedId":"%d","reason":"错误版本","version":99}
                                """.formatted(prepared.bed2Id)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));
        assertThat(bedStatus(prepared.bed1Id)).isEqualTo("OCCUPIED");

        mockMvc.perform(post("/api/inpatient/v1/encounters/" + prepared.encounterId + "/transfer")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-xfer-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetWardId":"%s","targetBedId":"%d","reason":"邻床调整","version":%d}
                                """.formatted(prepared.wardId, prepared.bed2Id, version)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bedId", is(Long.toString(prepared.bed2Id))));
        assertThat(bedStatus(prepared.bed1Id)).isEqualTo("CLEANING");
        assertThat(bedStatus(prepared.bed2Id)).isEqualTo("OCCUPIED");
    }

    @Test
    @DisplayName("重发住院号在作废原记录时失败会回滚新记录，随后真实重发成功")
    void reissueRollsBackInsertedCopyThenRealReissueWorks() throws Exception {
        Prepared prepared = prepare("E", false);
        EncounterCommandService local = service(throwingUpdate(encounterRepository, "模拟重发写入失败"), bedRepository);
        runAsHeadNurse(() -> assertThatThrownBy(() -> local.reissue(
                Long.toString(prepared.encounterId),
                "idem-t2c-reissue-fail",
                new com.carelink.inpatient.application.bed.BedModels.ReasonRequest("入院途径登记错误需重发住院号", 0L, null)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟重发写入失败"));
        assertThat(encounterCount(prepared.applicationId)).isEqualTo(1L);
        assertThat(encounterStatus(prepared.encounterId)).isEqualTo("PRE_ADMISSION");
        assertThat(currentEncounter(prepared.applicationId)).isEqualTo(prepared.encounterId);

        String nurse = token("2010", RoleCode.HEAD_NURSE);
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/encounters/" + prepared.encounterId + "/reissue-inpatient-no")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-reissue-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"入院途径登记错误需重发住院号\",\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("PRE_ADMISSION")))
                .andReturn();
        long newId = Long.parseLong(objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("encounterId").asText());
        assertThat(newId).isNotEqualTo(prepared.encounterId);
        assertThat(encounterStatus(prepared.encounterId)).isEqualTo("CANCELLED");
        assertThat(encounterCount(prepared.applicationId)).isEqualTo(2L);
        assertThat(currentEncounter(prepared.applicationId)).isEqualTo(newId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_encounter WHERE application_id = ? AND status <> 'CANCELLED'",
                Long.class,
                prepared.applicationId)).isEqualTo(1L);
    }

    @Test
    @DisplayName("B-03 预留床在病区停用后拒绝入院，床位仍是预留")
    void admitRejectsReservedBedWhenWardInactive() throws Exception {
        Prepared prepared = prepare("F");
        jdbcTemplate.update("UPDATE ward SET status = 'INACTIVE' WHERE id = ?", Long.parseLong(prepared.wardId));
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + prepared.encounterId + "/admit")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-admit-ward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"attendingDoctorId":"3003","residentDoctorId":"3001","careLevelId":"%s"}
                                """.formatted(prepared.careLevelId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(50005)));
        assertThat(encounterStatus(prepared.encounterId)).isEqualTo("PRE_ADMISSION");
        assertThat(bedStatus(prepared.bed1Id)).isEqualTo("RESERVED");
        assertThat(applicationStatus(prepared.applicationId)).isEqualTo("ACCEPTED");
    }

    private EncounterCommandService service(InpatientEncounterRepository encounters, BedRepository beds) {
        return new EncounterCommandService(
                encounters,
                applicationMapper,
                beds,
                assignmentMapper,
                doctorMapper,
                wardRepository,
                roomMapper,
                careLevelMapper,
                staffPort,
                patientPort,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                transactionManager,
                jdbcTemplate,
                bedProperties,
                recommendationMapper
        );
    }

    private static InpatientEncounterRepository throwingUpdate(InpatientEncounterRepository delegate, String message) {
        return (InpatientEncounterRepository) Proxy.newProxyInstance(
                InpatientEncounterRepository.class.getClassLoader(),
                new Class<?>[]{InpatientEncounterRepository.class},
                (proxy, method, args) -> {
                    if ("update".equals(method.getName())) {
                        throw new IllegalStateException(message);
                    }
                    return invoke(delegate, method, args);
                }
        );
    }

    private static InpatientEncounterRepository zeroUpdate(InpatientEncounterRepository delegate) {
        return (InpatientEncounterRepository) Proxy.newProxyInstance(
                InpatientEncounterRepository.class.getClassLoader(),
                new Class<?>[]{InpatientEncounterRepository.class},
                (proxy, method, args) -> {
                    if ("update".equals(method.getName())) {
                        return 0;
                    }
                    return invoke(delegate, method, args);
                }
        );
    }

    private static BedRepository zeroBedUpdate(BedRepository delegate) {
        return (BedRepository) Proxy.newProxyInstance(
                BedRepository.class.getClassLoader(),
                new Class<?>[]{BedRepository.class},
                (proxy, method, args) -> {
                    if ("update".equals(method.getName())) {
                        return 0;
                    }
                    return invoke(delegate, method, args);
                }
        );
    }

    @Test
    @DisplayName("B-03 入院时另选床位：原预留直接恢复可用，新床成为唯一在用床位")
    void admitWithDifferentBedReleasesReservation() throws Exception {
        Prepared p = prepare("G");
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        assertThat(bedStatus(p.bed1Id)).isEqualTo("RESERVED");
        mockMvc.perform(post("/api/inpatient/v1/encounters/{id}/admit", p.encounterId)
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-switch-at-admit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"bedId":"%d","attendingDoctorId":"3003","careLevelId":"%s"}
                                """.formatted(p.bed2Id, p.careLevelId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("IN_HOSPITAL")))
                .andExpect(jsonPath("$.data.bedId", is(Long.toString(p.bed2Id))));

        assertThat(applicationStatus(p.applicationId)).isEqualTo("ADMITTED");
        assertThat(encounterBed(p.encounterId)).isEqualTo(p.bed2Id);
        assertThat(bedStatus(p.bed1Id)).isEqualTo("AVAILABLE");
        assertThat(jdbcTemplate.queryForObject("SELECT current_encounter_id FROM bed WHERE id = ?",
                Long.class, p.bed1Id)).isNull();
        assertThat(bedStatus(p.bed2Id)).isEqualTo("OCCUPIED");
        assertThat(jdbcTemplate.queryForObject("SELECT current_encounter_id FROM bed WHERE id = ?",
                Long.class, p.bed2Id)).isEqualTo(p.encounterId);
        assertThat(jdbcTemplate.queryForList("""
                SELECT bed_id FROM bed_assignment WHERE encounter_id = ? AND status = 'RELEASED'
                AND ended_at IS NOT NULL
                """, Long.class, p.encounterId)).containsExactly(p.bed1Id);
        assertOnlyHeldBed(p, p.bed2Id, "ACTIVE");
    }

    @Test
    @DisplayName("B-03 入院重试：相同请求返回原版本，换键再次办理被拒且不重复分配床位和医生")
    void admitReplayDoesNotDuplicateAssignments() throws Exception {
        Prepared p = prepare("H");
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        String key = "idem-t2c-admit-replay";
        long version = admit(nurse, p, key);
        assertThat(admit(nurse, p, key)).isEqualTo(version);
        mockMvc.perform(post("/api/inpatient/v1/encounters/{id}/admit", p.encounterId)
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key + "-new")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(admitBody(p).toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(encounterCount(p.applicationId)).isEqualTo(1L);
        assertThat(doctorCount(p.encounterId)).isEqualTo(2L);
        assertOnlyHeldBed(p, p.bed1Id, "ACTIVE");
    }

    @Test
    @DisplayName("B-03 复用入院幂等键更改目标床位：拒绝请求并保持原床位归属")
    void changedBedOnAdmitReplayIsRejected() throws Exception {
        Prepared p = prepare("I");
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        String key = "idem-t2c-admit-changed";
        admit(nurse, p, key);
        var changed = admitBody(p).put("bedId", Long.toString(p.bed2Id));
        mockMvc.perform(post("/api/inpatient/v1/encounters/{id}/admit", p.encounterId)
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(changed.toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        assertThat(encounterBed(p.encounterId)).isEqualTo(p.bed1Id);
        assertThat(bedStatus(p.bed1Id)).isEqualTo("OCCUPIED");
        assertThat(bedStatus(p.bed2Id)).isEqualTo("AVAILABLE");
        assertOnlyHeldBed(p, p.bed1Id, "ACTIVE");
    }

    @Test
    @DisplayName("B-04 预住院不能提前转床：保留原预留，仍可在原床正式入院")
    void transferBeforeAdmissionDoesNotLoseReservation() throws Exception {
        Prepared p = prepare("J");
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        Long version = jdbcTemplate.queryForObject("SELECT version FROM inpatient_encounter WHERE id = ?",
                Long.class, p.encounterId);
        mockMvc.perform(post("/api/inpatient/v1/encounters/{id}/transfer", p.encounterId)
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-early-transfer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetBedId":"%d","reason":"邻床调整","version":%d}
                                """.formatted(p.bed2Id, version)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(encounterStatus(p.encounterId)).isEqualTo("PRE_ADMISSION");
        assertThat(bedStatus(p.bed1Id)).isEqualTo("RESERVED");
        assertThat(bedStatus(p.bed2Id)).isEqualTo("AVAILABLE");
        assertOnlyHeldBed(p, p.bed1Id, "RESERVED");
        admit(nurse, p, "idem-t2c-after-early-transfer");
        assertOnlyHeldBed(p, p.bed1Id, "ACTIVE");
    }

    private void assertOnlyHeldBed(Prepared p, long bedId, String status) {
        var held = jdbcTemplate.queryForList("""
                SELECT bed_id, status FROM bed_assignment
                WHERE encounter_id = ? AND status IN ('RESERVED', 'ACTIVE')
                """, p.encounterId);
        assertThat(held).hasSize(1);
        assertThat(held.get(0)).containsEntry("bed_id", bedId).containsEntry("status", status);
    }

    private Prepared prepare(String suffix) throws Exception {
        return prepare(suffix, true);
    }

    private Prepared prepare(String suffix, boolean reserveBed) throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String nurse = token("2010", RoleCode.HEAD_NURSE);
        String careLevelId = createCareLevel(admin, suffix);
        String roomTypeId = createRoomType(admin, suffix);
        String wardId = createWard(admin, suffix);
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2c-lay-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rooms":[{"roomNo":"9%s","roomTypeId":"%s","floorNo":"9F","genderRestriction":"MIXED","isolationLevel":"NONE","beds":[{"bedCode":"9%s-01","bedType":"STANDARD","status":"AVAILABLE"},{"bedCode":"9%s-02","bedType":"STANDARD","status":"AVAILABLE"}]}]}
                                """.formatted(suffix, roomTypeId, suffix, suffix)))
                .andExpect(status().isOk());
        long ward = Long.parseLong(wardId);
        Long bed1 = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, ward, "9" + suffix + "-01");
        Long bed2 = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, ward, "9" + suffix + "-02");
        // B/C 两条预住院记录在同一用例内并存，须属不同患者（同患者重复收住院已被拦截）
        String patientId = "C".equals(suffix) ? "10005" : "10001";
        String applicationBody = "10001".equals(patientId)
                ? "{\"patientId\":\"10001\",\"sourceType\":\"OUTPATIENT\",\"sourceRegistrationId\":\"50001\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"T2C-ATOMIC " + suffix + "\"}"
                : "{\"patientId\":\"" + patientId + "\",\"sourceType\":\"INTERNAL\",\"targetDepartmentId\":\"1001\",\"applicantDepartmentId\":\"1001\",\"admissionReason\":\"T2C-ATOMIC " + suffix + "\"}";
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2c-app-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(applicationBody))
                .andExpect(status().isCreated())
                .andReturn();
        long applicationId = Long.parseLong(objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("applicationId").asText());
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t2c-sub-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "idem-t2c-acc-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long encounterId = Long.parseLong(objectMapper.readTree(accepted.getResponse().getContentAsString())
                .path("data").path("encounterId").asText());
        if (reserveBed) {
            mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/bed-assignments")
                            .header("Authorization", nurse)
                            .header("Idempotency-Key", "idem-t2c-bed-" + suffix)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"bedId\":\"" + bed1 + "\",\"assignmentType\":\"ADMISSION\"}"))
                    .andExpect(status().isCreated());
        }
        return new Prepared(applicationId, encounterId, wardId, careLevelId, bed1, bed2);
    }

    private ObjectNode admitBody(Prepared p) {
        return objectMapper.createObjectNode()
                .put("attendingDoctorId", "3003")
                .put("residentDoctorId", "3001")
                .put("careLevelId", p.careLevelId);
    }

    private long admit(String nurse, Prepared prepared, String key) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/encounters/" + prepared.encounterId + "/admit")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(admitBody(prepared).toString()))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("version").asLong();
    }

    private String createCareLevel(String admin, String suffix) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/care-levels")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2c-cl-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"levelCode":"T2CCL-%s","levelName":"T2C护理","levelOrder":2,"dailyFee":80.00,"status":"ACTIVE"}
                                """.formatted(suffix)))
                .andExpect(status().isCreated())
                .andReturn();
        return text(result, "careLevelId");
    }

    private String createRoomType(String admin, String suffix) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2c-rt-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"T2CRT-%s","typeName":"T2C房型","bedCount":2,"dailyFee":120.00,"status":"ACTIVE"}
                                """.formatted(suffix)))
                .andExpect(status().isCreated())
                .andReturn();
        return text(result, "roomTypeId");
    }

    private String createWard(String admin, String suffix) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t2c-ward-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"T2C-%s","wardName":"T2C病区","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(suffix)))
                .andExpect(status().isCreated())
                .andReturn();
        return text(result, "wardId");
    }

    private String text(MvcResult result, String field) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path(field).asText();
    }

    private void deleteApplicationTree(long applicationId) {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId
        ).forEach(encounterId -> {
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_order WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("UPDATE bed SET current_encounter_id = NULL WHERE current_encounter_id = ?", encounterId);
        });
        jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE application_id = ?", applicationId);
        jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", applicationId);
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

    private String encounterStatus(long encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_encounter WHERE id = ?", String.class, encounterId);
    }

    private String bedStatus(long bedId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bed WHERE id = ?", String.class, bedId);
    }

    private String applicationStatus(long applicationId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM inpatient_application WHERE id = ?", String.class, applicationId);
    }

    private Long doctorCount(long encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doctor_assignment WHERE encounter_id = ?", Long.class, encounterId);
    }

    private Long encounterBed(long encounterId) {
        return jdbcTemplate.queryForObject(
                "SELECT bed_id FROM inpatient_encounter WHERE id = ?", Long.class, encounterId);
    }

    private Long encounterCount(long applicationId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId);
    }

    private Long currentEncounter(long applicationId) {
        return jdbcTemplate.queryForObject(
                "SELECT current_encounter_id FROM inpatient_application WHERE id = ?", Long.class, applicationId);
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

    private record Prepared(
            long applicationId,
            long encounterId,
            String wardId,
            String careLevelId,
            long bed1Id,
            long bed2Id
    ) {
    }
}
