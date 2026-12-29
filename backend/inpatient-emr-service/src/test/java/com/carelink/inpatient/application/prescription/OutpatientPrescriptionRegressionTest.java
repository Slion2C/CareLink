package com.carelink.inpatient.application.prescription;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.application.port.FilePort;
import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiDrugPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 7C-2 处方回归：幂等/50008、权限矩阵、unchecked 警告透出、examOrder 归属、
 * 取消乐观锁、归档幂等与上传失败 424、回写状态机与通知失败降级。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientPrescriptionRegressionTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private EmrRecordRepository emrRecordRepository;
    @Autowired private EmrRecordVersionMapper emrRecordVersionMapper;
    @SpyBean private LiDrugPort liDrugPort;
    @SpyBean private FilePort filePort;
    @SpyBean private NotificationPort notificationPort;

    private final List<Long> createdRxIds = new ArrayList<>();
    private final List<Long> createdEmrIds = new ArrayList<>();
    private final List<Long> createdExamOrderIds = new ArrayList<>();

    @BeforeEach
    void resetAll() {
        Mockito.reset(liDrugPort, filePort, notificationPort);
        if (outpatientPort instanceof StubOutpatientPort stub) {
            stub.resetQueueForDate(LocalDate.now(ZoneId.of("Asia/Shanghai")));
        }
        if (liDrugPort instanceof StubLiDrugPort stub) {
            stub.resetCatalog();
        }
    }

    @AfterEach
    void cleanup() {
        for (Long rxId : createdRxIds) {
            jdbcTemplate.update("DELETE FROM pharmacy_check_in WHERE prescription_id = ?", rxId);
            jdbcTemplate.update("DELETE FROM prescription_item WHERE prescription_id = ?", rxId);
            jdbcTemplate.update("DELETE FROM prescription WHERE id = ?", rxId);
        }
        for (Long emrId : createdEmrIds) {
            jdbcTemplate.update("DELETE FROM emr_archive WHERE record_id = ?", emrId);
            jdbcTemplate.update("DELETE FROM emr_record_version WHERE record_id = ?", emrId);
            jdbcTemplate.update("DELETE FROM emr_record WHERE id = ?", emrId);
        }
        for (Long examId : createdExamOrderIds) {
            jdbcTemplate.update("DELETE FROM exam_order WHERE id = ?", examId);
        }
        createdRxIds.clear();
        createdEmrIds.clear();
        createdExamOrderIds.clear();
        Mockito.reset(liDrugPort, filePort, notificationPort);
        if (liDrugPort instanceof StubLiDrugPort stub) {
            stub.resetCatalog();
        }
    }

    private String tag() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    private String token(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private JsonNode createPrescription(String doctorToken, String registrationId, String key, String body) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/" + registrationId + "/prescriptions")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        createdRxIds.add(Long.parseLong(data.path("prescriptionId").asText()));
        return data;
    }

    private String singleDrugBody(String drugId, String number) {
        return """
                {
                  "diagnosis": "急性支气管炎",
                  "items": [{ "drugId": "%s", "drugUsage": "每次1粒，每日3次", "drugNumber": %s }]
                }
                """.formatted(drugId, number);
    }

    private EmrRecordEntity insertEmr(long registrationId, long patientId, String status, String tag) {
        EmrRecordEntity record = new EmrRecordEntity();
        record.setRecordNo("EMR-RXREG-" + tag);
        record.setPatientId(patientId);
        record.setEmrCategory("OUTPATIENT");
        record.setRegistrationId(registrationId);
        record.setRecordType("OUTPATIENT_NOTE");
        record.setTitle("门诊初诊病历");
        record.setRecordDate(LocalDate.of(2026, 12, 21));
        record.setRecordSeq(1);
        record.setTemplateId(1L);
        record.setTemplateVersion("v1");
        record.setAuthorDoctorId(3001L);
        record.setDepartmentId(1001L);
        record.setStatus(status);
        record.setCreationSource("MANUAL");
        record.setVersion(0);
        if ("SIGNED".equals(status) || "ARCHIVED".equals(status)) {
            record.setSignedAt(LocalDateTime.now());
            record.setSignedBy(3001L);
        }
        emrRecordRepository.insert(record);
        createdEmrIds.add(record.getId());

        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(1);
        version.setContentJson("{\"sections\":[{\"code\":\"initialDiagnosis\",\"title\":\"初步诊断\",\"content\":\"急性支气管炎\"}]}");
        version.setPlainText("主诉咳嗽3天；初步诊断：急性支气管炎");
        version.setContentHash("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        version.setSource("MANUAL");
        version.setVersionStatus("SIGNED".equals(status) || "ARCHIVED".equals(status) ? "SIGNED" : "DRAFT");
        version.setCreatedBy(2001L);
        emrRecordVersionMapper.insert(version);

        record.setCurrentVersionId(version.getId());
        emrRecordRepository.updateById(record);
        return record;
    }

    private void insertExamOrder(long id, long registrationId, long patientId) {
        jdbcTemplate.update("""
                INSERT INTO exam_order
                  (id, exam_order_no, registration_id, patient_id, doctor_id, department_id,
                   total_amount, item_count, all_done, advice_status, cancel_state, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, "EO-RX-" + id, registrationId, patientId, 3001L, 1001L,
                45.00, 1, 0, "NONE", "NONE", 0);
        createdExamOrderIds.add(id);
    }

    @Test
    @DisplayName("药品相互作用服务异常时拒绝开方，不留处方头或明细")
    void interactionFailureDoesNotPersistPrescription() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING, Set.of());
        String sql = """
                SELECT p.id, i.id AS item_id FROM prescription p
                LEFT JOIN prescription_item i ON i.prescription_id = p.id
                WHERE p.registration_id = 60001 ORDER BY p.id, i.id
                """;
        var before = jdbcTemplate.queryForList(sql);
        doThrow(new IllegalStateException("interaction service unavailable")).when(liDrugPort).checkInteractions(any());
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-unavailable-" + tag())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(singleDrugBody("5", "1")))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        Mockito.verify(liDrugPort).checkInteractions(any());
        assertThat(jdbcTemplate.queryForList(sql)).isEqualTo(before);
    }

    @Test
    @DisplayName("已取消的处方不能触发门诊病历归档")
    void cancelledPrescriptionCannotArchiveSignedRecord() throws Exception {
        String tag = tag();
        String doctor = token("2001", RoleCode.ATTENDING, Set.of());
        String id = createPrescription(doctor, "60001", "rx-before-cancel-" + tag, singleDrugBody("5", "1"))
                .path("prescriptionId").asText();
        EmrRecordEntity record = insertEmr(60001L, 10001L, "SIGNED", tag + "C");
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/{id}/cancel", id)
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-before-archive-" + tag)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"暂缓取药\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/{id}/archive-emr", id)
                        .header("Authorization", doctor).header("Idempotency-Key", "rx-after-cancel-" + tag))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM emr_record WHERE id = ?",
                String.class, record.getId())).isEqualTo("SIGNED");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM emr_archive WHERE record_id = ?",
                Integer.class, record.getId())).isZero();
    }

    @Test
    @DisplayName("幂等重放/50008、SH-RX-01 跨医生 403、unchecked 警告透出、权限矩阵与内部缺 scope/纯 PATIENT 403")
    void idempotencyAuthMatrixAndUncheckedWarnings() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING, Set.of());
        String doctorCross = token("2002", RoleCode.RESIDENT, Set.of());
        String patientSelf = token("10001", RoleCode.PATIENT, Set.of());
        String patientOther = token("10002", RoleCode.PATIENT, Set.of());
        String admin = token("1001", RoleCode.ADMIN, Set.of());
        String qc = token("4001", RoleCode.QC_OFFICER, Set.of());
        String noScope = token("2001", RoleCode.ATTENDING, Set.of());
        String patientWriteScope = token("10001", RoleCode.PATIENT, Set.of("shen.rx:write"));
        String tag = tag();

        // 跨医生开方（60003 归属 3002）-> 403
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60003/prescriptions")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-cross-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(singleDrugBody("5", "1")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 强制 LiDrugPort 返回 unchecked=true 警告，验证建方成功且响应透出
        doReturn(new LiDrugPort.InteractionCheckResult(true, false, List.of(
                new LiDrugPort.InteractionWarning("5", "6", "UNKNOWN", "知识库不足，需药师复核")
        ))).when(liDrugPort).checkInteractions(any());
        String body = singleDrugBody("5", "2");
        JsonNode created = createPrescription(doctor, "60001", "rx-idem-" + tag, body);
        String rxId = created.path("prescriptionId").asText();
        String rxNo = created.path("prescriptionNo").asText();
        assertThat(created.path("interactionUnchecked").asBoolean()).isTrue();
        assertThat(created.path("interactionWarnings")).hasSize(1);
        assertThat(created.path("interactionWarnings").get(0).path("severity").asText()).isEqualTo("UNKNOWN");
        assertThat(created.path("totalAmount").decimalValue()).isEqualByComparingTo("36.00");

        // 同键同体重放返回同一处方
        MvcResult replay = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-idem-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.prescriptionId", is(rxId)))
                .andReturn();
        assertThat(objectMapper.readTree(replay.getResponse().getContentAsString()).path("data").path("prescriptionNo").asText())
                .isEqualTo(rxNo);

        // 同键异体 50008（不得因已有进行中处方而误报 409）
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-idem-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(singleDrugBody("6", "1")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // SH-RX-02 权限矩阵：本人 200、他人 403、跨科室医生 403、ADMIN 403、QC 200
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId).header("Authorization", patientSelf))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId).header("Authorization", patientOther))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId).header("Authorization", doctorCross))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId).header("Authorization", admin))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId).header("Authorization", qc))
                .andExpect(status().isOk());
        // SH-RX-03 挂号查询权限矩阵
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/prescriptions").header("Authorization", doctorCross))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/prescriptions").header("Authorization", admin))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/prescriptions").header("Authorization", qc))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)));
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/prescriptions").header("Authorization", patientSelf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)));
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/prescriptions").header("Authorization", patientOther))
                .andExpect(status().isForbidden());

        // 内部接口缺 scope / 纯 PATIENT 带 write scope 均 403
        mockMvc.perform(get("/internal/shen/v1/prescriptions/" + rxNo).header("Authorization", noScope))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/internal/shen/v1/prescriptions/" + rxNo + "/check-in").header("Authorization", noScope))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", patientWriteScope)
                        .header("Idempotency-Key", "rx-noscope-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"CALLED\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 跨科室医生/ADMIN 签到药房 403
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", doctorCross)
                        .header("Idempotency-Key", "rx-chk-cross-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "rx-chk-admin-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", qc)
                        .header("Idempotency-Key", "rx-chk-qc-" + tag))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("examOrderId 归属校验与 SH-RX-04 乐观锁/取消幂等/非 CONFIRMED 409")
    void examOrderOwnershipAndCancelOptimisticLock() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING, Set.of());
        String tag = tag();
        long examOtherReg = 881001L;
        long examOwnReg = 881002L;
        insertExamOrder(examOtherReg, 50001L, 10001L);
        insertExamOrder(examOwnReg, 60001L, 10001L);

        // examOrderId 不存在 -> 404
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-exam-missing-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎",
                                  "examOrderId": "777777",
                                  "items": [{ "drugId": "5", "drugUsage": "每日3次", "drugNumber": 1 }]
                                }
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is(ErrorCode.NOT_FOUND.getCode())));

        // examOrderId 跨挂号 -> 409
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-exam-cross-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎",
                                  "examOrderId": "%d",
                                  "items": [{ "drugId": "5", "drugUsage": "每日3次", "drugNumber": 1 }]
                                }
                                """.formatted(examOtherReg)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 归属本挂号 -> 201
        JsonNode created = createPrescription(doctor, "60001", "rx-exam-ok-" + tag, """
                {
                  "diagnosis": "急性支气管炎",
                  "examOrderId": "%d",
                  "items": [{ "drugId": "5", "drugUsage": "每日3次", "drugNumber": 1 }]
                }
                """.formatted(examOwnReg));
        String rxId = created.path("prescriptionId").asText();
        assertThat(created.path("examOrderId").asText()).isEqualTo(String.valueOf(examOwnReg));

        // SH-RX-04 过期 version -> 50007
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-cancel-stale-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":99,\"reason\":\"患者暂缓取药\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // 取消成功（无 version 时允许），同键同体重放，新键再次取消 409
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-cancel-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者暂缓取药\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CANCELLED")))
                .andExpect(jsonPath("$.data.returnReason", is("患者暂缓取药")));
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-cancel-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者暂缓取药\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CANCELLED")));
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-cancel-again-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("SH-RX-05 归档幂等返回 ACTIVE 原归档；上传失败 424 且绝不改 emr_record 状态")
    void archiveIdempotentAndUploadFailureKeepsRecordUnchanged() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING, Set.of());
        String tag = tag();
        JsonNode created = createPrescription(doctor, "60001", "rx-arch-create-" + tag, singleDrugBody("5", "1"));
        String rxId = created.path("prescriptionId").asText();
        EmrRecordEntity signed = insertEmr(60001L, 10001L, "SIGNED", tag + "A");

        MvcResult first = mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/archive-emr")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-arch-1-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andExpect(jsonPath("$.data.recordId", is(String.valueOf(signed.getId()))))
                .andReturn();
        JsonNode firstData = objectMapper.readTree(first.getResponse().getContentAsString()).path("data");
        String archiveId = firstData.path("archiveId").asText();
        assertThat(firstData.has("storageUri")).isFalse();

        // 换幂等键再次归档：已存在当前版本 ACTIVE 归档 -> 幂等返回原归档，不重复上传
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/archive-emr")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-arch-2-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.archiveId", is(archiveId)))
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_archive WHERE record_id = ? AND status = 'ACTIVE'",
                Integer.class, signed.getId());
        assertThat(activeCount).isEqualTo(1);

        // 第二个挂号：上传 COM-12 失败 -> 424 且 emr_record 仍为 SIGNED，不产生 ACTIVE 归档
        JsonNode created2 = createPrescription(doctor, "50001", "rx-arch-create2-" + tag, singleDrugBody("5", "1"));
        String rxId2 = created2.path("prescriptionId").asText();
        EmrRecordEntity signed2 = insertEmr(50001L, 10001L, "SIGNED", tag + "B");
        doThrow(new DomainExceptions.ExternalServiceException("COM-12 上传失败"))
                .when(filePort).uploadFile(any(), anyString());
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId2 + "/archive-emr")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-arch-fail-" + tag))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId2).header("Authorization", doctor))
                .andExpect(status().isOk());
        String recordStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM emr_record WHERE id = ?", String.class, signed2.getId());
        assertThat(recordStatus).isEqualTo("SIGNED");
        Integer active2 = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_archive WHERE record_id = ? AND status = 'ACTIVE'",
                Integer.class, signed2.getId());
        assertThat(active2).isZero();

        // 恢复上传重试成功激活
        doCallRealMethod().when(filePort).uploadFile(any(), anyString());
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId2 + "/archive-emr")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "rx-arch-retry-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM emr_record WHERE id = ?",
                String.class, signed2.getId())).isEqualTo("ARCHIVED");
    }

    @Test
    @DisplayName("SH-RX-07 非法状态/非法跳态/禁止回写 CONFIRMED·CANCELLED·LEGACY、shortages 落盘与通知失败降级 200")
    void pharmacyStatusValidationShortagesAndNotificationDegradation() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING, Set.of());
        String patient = token("10001", RoleCode.PATIENT, Set.of());
        String liWriter = token("2001", RoleCode.ATTENDING, Set.of("shen.rx:write"));
        String tag = tag();

        JsonNode rx = createPrescription(doctor, "60001", "rx-status-create-" + tag, singleDrugBody("5", "1"));
        String rxNo = rx.path("prescriptionNo").asText();
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "rx-status-chk-" + tag))
                .andExpect(status().isOk());

        // 禁止回写 CONFIRMED / CANCELLED / LEGACY -> 400/50001
        for (String forbidden : List.of("CONFIRMED", "CANCELLED", "LEGACY")) {
            mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                            .header("Authorization", liWriter)
                            .header("Idempotency-Key", "rx-status-bad-" + forbidden + "-" + tag)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"pharmacyStatus\":\"" + forbidden + "\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));
        }
        // CHECKED_IN -> REVIEWED 非法跳态 -> 409
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "rx-status-skip-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"REVIEWED\",\"reviewResult\":\"PASS\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        // reviewResult 非法 400
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "rx-status-badreview-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"CALLED\",\"reviewResult\":\"MAYBE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 通知失败不阻断 200；RETURNED + shortages 落盘
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "rx-status-call-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"CALLED\",\"pharmacistId\":\"41\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CALLED")));
        doThrow(new DomainExceptions.ExternalServiceException("通知服务不可用"))
                .when(notificationPort).sendBatch(any(), anyString(), any(), anyString(), anyString());
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "rx-status-return-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pharmacyStatus": "RETURNED",
                                  "pharmacistId": "41",
                                  "returnReason": "药房缺货退回",
                                  "shortages": [
                                    { "prescriptionItemId": "1", "drugId": "5", "requiredQuantity": 1, "stockQuantity": 0 }
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("RETURNED")))
                .andExpect(jsonPath("$.data.returnReason", is("药房缺货退回")))
                .andExpect(jsonPath("$.data.shortages[0].drugId", is("5")))
                .andExpect(jsonPath("$.data.shortages[0].requiredQuantity", is(1)));
        // 已 RETURNED 终态（转换表无出边）再次推进 -> 409/50005
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "rx-status-after-return-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"CALLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        doCallRealMethod().when(notificationPort).sendBatch(any(), anyString(), any(), anyString(), anyString());

        // CONFIRMED -> CHECKED_IN 由 SH-RX-07 补签到记录与时间；随后 REJECTED 成功
        JsonNode rx2 = createPrescription(doctor, "50001", "rx-status-create2-" + tag, singleDrugBody("6", "1"));
        String rx2Id = rx2.path("prescriptionId").asText();
        String rx2No = rx2.path("prescriptionNo").asText();
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rx2No + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "rx-status-chk-direct-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"CHECKED_IN\",\"checkInTime\":\"2026-12-21T10:00:00+08:00\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.checkInTime").value(org.hamcrest.Matchers.notNullValue()))
                .andExpect(jsonPath("$.data.arriveTime").value(org.hamcrest.Matchers.notNullValue()));
        Integer checkInCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pharmacy_check_in WHERE prescription_no = ?", Integer.class, rx2No);
        assertThat(checkInCount).isEqualTo(1);
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rx2No + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "rx-status-reject-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"REJECTED\",\"returnReason\":\"处方审核不通过\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("REJECTED")));
        assertThat(Long.parseLong(rx2Id)).isPositive();
    }
}
