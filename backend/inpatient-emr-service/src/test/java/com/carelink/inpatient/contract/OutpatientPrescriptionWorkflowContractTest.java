package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiDrugPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY Wave 7C-2（门诊处方、开方后归档、药房签到与驳回/缺药重开闭环 S4~S6 + SH-RX-01~07 + SH-CHK-03~04）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientPrescriptionWorkflowContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private LiDrugPort liDrugPort;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private EmrRecordMapper emrRecordMapper;
    @Autowired private EmrRecordVersionMapper emrRecordVersionMapper;

    private final List<Long> createdRxIds = new ArrayList<>();
    private final List<Long> createdEmrIds = new ArrayList<>();

    @BeforeEach
    void resetStubs() {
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
        createdRxIds.clear();
        createdEmrIds.clear();
        if (liDrugPort instanceof StubLiDrugPort stub) {
            stub.resetCatalog();
        }
    }

    private String tokenFor(String userId, RoleCode role) {
        return tokenFor(userId, role, Set.of());
    }

    private String tokenFor(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private EmrRecordEntity insertOutpatientEmr(long registrationId, long patientId, String status, String tag) {
        EmrRecordEntity record = new EmrRecordEntity();
        record.setRecordNo("EMR-RX-" + tag);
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
        emrRecordMapper.insert(record);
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
        emrRecordMapper.updateById(record);
        return record;
    }

    @Test
    @DisplayName("SH-RX-01 四重安全门禁：权威定价、库存不足409、相互作用阻断409、过敏史UNKNOWN与青霉素命中硬拦截409")
    void prescriptionSafetyGatesContract() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1) 患者 10002（挂号 60002）过敏史 UNKNOWN -> 硬拦截 409/50005
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60002/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-unk-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎",
                                  "items": [{ "drugId": "6", "drugUsage": "每次1粒，每日2次", "drugNumber": 1 }]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 2) 患者 10005（挂号 50005，已知青霉素过敏）开阿莫西林（drugId=5，BETA_LACTAM）-> 硬拦截 409/50005
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50005/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-alg-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性扁桃体炎",
                                  "items": [{ "drugId": "5", "drugUsage": "每次1粒，每日3次", "drugNumber": 2 }]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 3) 患者 10001（挂号 60001，NONE_KNOWN）库存不足（drugId=9 库存 1 要 5 盒）-> 409/50005
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-stk-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "流行性感冒",
                                  "items": [{ "drugId": "9", "drugUsage": "每次1粒，每日2次", "drugNumber": 5 }]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 4) 患者 10001 高危相互作用阻断（华法林 7 + 阿司匹林 8）-> 409/50005
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-int-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "心房颤动",
                                  "items": [
                                    { "drugId": "7", "drugUsage": "每日1次", "drugNumber": 1 },
                                    { "drugId": "8", "drugUsage": "每日1次", "drugNumber": 1 }
                                  ]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 5) 停用药品（drugId=99）-> 409/50005；李组药品服务故障（drugId=999）-> 424/50010
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-dis-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "上呼吸道感染",
                                  "items": [{ "drugId": "99", "drugUsage": "每日1次", "drugNumber": 1 }]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-424-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "上呼吸道感染",
                                  "items": [{ "drugId": "999", "drugUsage": "每日1次", "drugNumber": 1 }]
                                }
                                """))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
    }

    @Test
    @DisplayName("SH-RX-01/02/03/05/06/07 + SH-CHK-03/04：开方→未签名禁归档→签名后归档→患者本人签到→李组推进至发药且归档病历不可变")
    void fullDispenseAndImmutableArchiveWorkflow() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String patient10001 = tokenFor("10001", RoleCode.PATIENT);
        String otherPatient = tokenFor("10002", RoleCode.PATIENT);
        String admin = tokenFor("1001", RoleCode.ADMIN);
        String qc = tokenFor("4001", RoleCode.QC_OFFICER);
        String liReader = tokenFor("2001", RoleCode.ATTENDING, Set.of("shen.rx:read"));
        String liWriter = tokenFor("2001", RoleCode.ATTENDING, Set.of("shen.rx:write"));
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1) SH-RX-01 合法开方（挂号 60001 患者 10001，阿莫西林 5 x 2 = 36.00）
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎",
                                  "items": [
                                    { "drugId": "5", "drugUsage": "每次1粒，每日3次", "drugNumber": 2 }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andExpect(jsonPath("$.data.doctorId", is("3001")))
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CONFIRMED")))
                .andExpect(jsonPath("$.data.totalAmount", is(36.0)))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].prescriptionItemId", notNullValue()))
                .andExpect(jsonPath("$.data.items[0].drugPrice", is(18.0)))
                .andExpect(jsonPath("$.data.items[0].amount", is(36.0)))
                .andReturn();
        JsonNode rxNode = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data");
        String rxId = rxNode.path("prescriptionId").asText();
        String rxNo = rxNode.path("prescriptionNo").asText();
        String itemId = rxNode.path("items").get(0).path("prescriptionItemId").asText();
        createdRxIds.add(Long.parseLong(rxId));
        assertThat(rxNo).startsWith("CF");

        // 同一挂号已有进行中处方，直接重复开方 -> 409/50005
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-dup-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "重复开方",
                                  "items": [{ "drugId": "6", "drugUsage": "每日1次", "drugNumber": 1 }]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 2) SH-RX-02 患者本人可读，他人 403；SH-RX-03 按挂号查询
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId)
                        .header("Authorization", patient10001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.prescriptionNo", is(rxNo)));
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rxId)
                        .header("Authorization", otherPatient))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", doc3001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)));

        // 3) SH-RX-05：未签名门诊病历严禁归档 -> 409/50005；签名后归档成功（且无 storageUri）
        EmrRecordEntity emr = insertOutpatientEmr(60001L, 10001L, "DRAFT", tag);
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/archive-emr")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-arch-draft-" + tag))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        jdbcTemplate.update("UPDATE emr_record SET status = 'SIGNED', signed_at = CURRENT_TIMESTAMP, signed_by = 3001 WHERE id = ?", emr.getId());
        jdbcTemplate.update("UPDATE emr_record_version SET version_status = 'SIGNED' WHERE id = ?", emr.getCurrentVersionId());

        MvcResult archRes = mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/archive-emr")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-arch-ok-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recordId", is(String.valueOf(emr.getId()))))
                .andExpect(jsonPath("$.data.archiveId", notNullValue()))
                .andExpect(jsonPath("$.data.fileId", notNullValue()))
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andReturn();
        JsonNode archData = objectMapper.readTree(archRes.getResponse().getContentAsString()).path("data");
        assertThat(archData.has("storageUri")).isFalse();
        String archiveIdBeforeDispense = archData.path("archiveId").asText();

        // 4) SH-CHK-04 签到前返回 NOT_CHECKED_IN；SH-CHK-03 拒绝他人/ADMIN/QC，允许患者本人 COM-18 签到
        mockMvc.perform(get("/internal/shen/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", liReader))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("NOT_CHECKED_IN")))
                .andExpect(jsonPath("$.data.checkedInAt", nullValue()))
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CONFIRMED")));

        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", otherPatient)
                        .header("Idempotency-Key", "idem-chk-other-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-chk-admin-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", qc)
                        .header("Idempotency-Key", "idem-chk-qc-" + tag))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", patient10001)
                        .header("Idempotency-Key", "idem-chk-ok-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.checkedInAt", notNullValue()));

        mockMvc.perform(get("/internal/shen/v1/prescriptions/" + rxNo + "/check-in")
                        .header("Authorization", liReader))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CHECKED_IN")));

        // 已进入药房签到流程后，SH-RX-04 取消必须拒绝 409/50005
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rxId + "/cancel")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-cancel-late-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"误操作\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 5) SH-RX-06 李组按处方号读取完整头+明细（含 prescriptionItemId）
        mockMvc.perform(get("/internal/shen/v1/prescriptions/" + rxNo)
                        .header("Authorization", liReader))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.prescriptionNo", is(rxNo)))
                .andExpect(jsonPath("$.data.items[0].prescriptionItemId", is(itemId)))
                .andExpect(jsonPath("$.data.items[0].drugId", is("5")));

        // 6) SH-RX-07 药房推进：CALLED -> REVIEWED -> WAIT_PAY -> 未付费禁 DISPENSED -> PAID 后 DISPENSED
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-st-call-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"CALLED\",\"pharmacistId\":\"41\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CALLED")));

        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-st-rev-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"REVIEWED\",\"pharmacistId\":\"41\",\"reviewResult\":\"PASS\",\"reviewRemark\":\"同意发药\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("REVIEWED")));

        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-st-pay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"WAIT_PAY\",\"payOrderNo\":\"PAYRX001\",\"payStatus\":\"PENDING_PAYMENT\",\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("WAIT_PAY")))
                .andExpect(jsonPath("$.data.payOrderNo", is("PAYRX001")));

        // 未缴费不得发药 -> 409/50005
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-st-disp-unpaid-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"DISPENSED\",\"payStatus\":\"PENDING_PAYMENT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 已缴费回写 DISPENSED 成功，且已归档病历绝不被修改
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rxNo + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-st-disp-paid-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"DISPENSED\",\"payOrderNo\":\"PAYRX001\",\"payStatus\":\"PAID\",\"pharmacistId\":\"41\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("DISPENSED")))
                .andExpect(jsonPath("$.data.dispensedAt", notNullValue()));

        Integer archiveCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emr_archive WHERE record_id = ? AND status = 'ACTIVE'",
                Integer.class, emr.getId());
        Long activeArchiveId = jdbcTemplate.queryForObject(
                "SELECT id FROM emr_archive WHERE record_id = ? AND status = 'ACTIVE'",
                Long.class, emr.getId());
        assertThat(archiveCount).isEqualTo(1);
        assertThat(String.valueOf(activeArchiveId)).isEqualTo(archiveIdBeforeDispense);
    }

    @Test
    @DisplayName("驳回/缺药打回重开与取消门禁：RETURNED(带shortages) -> 带 previousPrescriptionNo 重开置旧方 LEGACY(禁签禁推) -> CONFIRMED 阶段可取消")
    void returnedReopenToLegacyAndConfirmCancelContract() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String patient10001 = tokenFor("10001", RoleCode.PATIENT);
        String liWriter = tokenFor("2001", RoleCode.ATTENDING, Set.of("shen.rx:write"));
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1) 为挂号 50001（patientId=10001, doctorId=3001）开具原方
        MvcResult firstRes = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-r1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎",
                                  "items": [{ "drugId": "9", "drugUsage": "每次1粒", "drugNumber": 1 }]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode rx1 = objectMapper.readTree(firstRes.getResponse().getContentAsString()).path("data");
        String rx1Id = rx1.path("prescriptionId").asText();
        String rx1No = rx1.path("prescriptionNo").asText();
        String rx1ItemId = rx1.path("items").get(0).path("prescriptionItemId").asText();
        createdRxIds.add(Long.parseLong(rx1Id));

        // 签到并推进到 WAIT_PAY
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rx1No + "/check-in")
                        .header("Authorization", patient10001)
                        .header("Idempotency-Key", "idem-rx-r1-chk-" + tag))
                .andExpect(status().isOk());

        // 回写 RETURNED 缺 returnReason -> 400/50001
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rx1No + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-rx-ret-noreason-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"RETURNED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 带 returnReason 与 shortages 回写 RETURNED 成功
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rx1No + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-rx-ret-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pharmacyStatus": "RETURNED",
                                  "pharmacistId": "41",
                                  "returnReason": "发药时奥司他韦胶囊库存不足",
                                  "shortages": [
                                    { "prescriptionItemId": "%s", "drugId": "9", "requiredQuantity": 1, "stockQuantity": 0 }
                                  ]
                                }
                                """.formatted(rx1ItemId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("RETURNED")))
                .andExpect(jsonPath("$.data.returnReason", is("发药时奥司他韦胶囊库存不足")));

        // 2) 存在未归档/未替换的 RETURNED 处方时，重开不带 previousPrescriptionNo -> 409/50005
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-r2-noprev-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎",
                                  "items": [{ "drugId": "6", "drugUsage": "每日2次", "drugNumber": 1 }]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 带正确 previousPrescriptionNo 重开成功，原方自动置 LEGACY
        MvcResult secondRes = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50001/prescriptions")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-r2-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎（换药重开）",
                                  "previousPrescriptionNo": "%s",
                                  "items": [{ "drugId": "6", "drugUsage": "每次1粒，每日2次", "drugNumber": 1 }]
                                }
                                """.formatted(rx1No)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CONFIRMED")))
                .andExpect(jsonPath("$.data.previousPrescriptionNo", is(rx1No)))
                .andReturn();
        String rx2Id = objectMapper.readTree(secondRes.getResponse().getContentAsString()).path("data").path("prescriptionId").asText();
        createdRxIds.add(Long.parseLong(rx2Id));

        // 核实原方已变更为 LEGACY，且 LEGACY 禁止签到与李组推进
        mockMvc.perform(get("/api/inpatient/v1/prescriptions/" + rx1Id)
                        .header("Authorization", doc3001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("LEGACY")));
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rx1No + "/check-in")
                        .header("Authorization", patient10001)
                        .header("Idempotency-Key", "idem-rx-legacy-chk-" + tag))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/internal/shen/v1/prescriptions/" + rx1No + "/pharmacy-status")
                        .header("Authorization", liWriter)
                        .header("Idempotency-Key", "idem-rx-legacy-push-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"CALLED\",\"pharmacistId\":\"41\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 3) 新方尚在 CONFIRMED 未进药房流程，允许原开单医生取消为 CANCELLED
        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + rx2Id + "/cancel")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-rx-r2-cancel-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者暂缓取药\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pharmacyStatus", is("CANCELLED")));
    }
}
