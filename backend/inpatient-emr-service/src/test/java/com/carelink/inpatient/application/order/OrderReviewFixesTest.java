package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.allergy.LocalAllergyLookup;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderModels.VersionedActionRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.InpatientException;
import com.carelink.inpatient.application.nursing.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.PatientPort.AllergyItem;
import com.carelink.inpatient.application.port.PatientPort.AllergyProfile;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * review-t3a-01 的回归：预览时间、驳回通知、停嘱三态、过敏核对与护士编号。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrderReviewFixesTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private WardRepository wardRepository;
    @Autowired private DoctorAssignmentMapper doctorAssignmentMapper;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private InpatientOrderMapper orderMapper;
    @Autowired private OrderItemMapper itemMapper;
    @Autowired private OrderExecutionPlanMapper planMapper;
    @Autowired private ExecutionTaskMapper taskMapper;
    @Autowired private InpatientChargeItemMapper chargeMapper;
    @Autowired private InpatientEncounterRepository encounterRepository;
    @Autowired private OrderQueryService queries;
    @Autowired private StaffPort staffPort;
    @Autowired private PatientPort patientPort;
    @Autowired private NotificationPort notificationPort;
    @Autowired private InpatientNursePolicy nursePolicy;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private org.apache.ibatis.session.SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private LocalAllergyLookup localAllergyLookup;

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T3A-ORD-R2%'",
                Long.class
        ).forEach(this::deleteApplication);
        List<Long> wardIds = jdbcTemplate.queryForList(
                "SELECT id FROM ward WHERE ward_code LIKE 'W-T3A-R2%'", Long.class);
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        jdbcTemplate.update("DELETE FROM room_type WHERE type_code LIKE 'RT_T3A_R2%'");
    }

    @Test
    @DisplayName("dryRun 预览把 +08:00 的开始时间规范成 UTC")
    void dryRunStartTimeUsesUtc() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String encounterId = admit(admin, doctor, headNurse, "10001", "R2DRY", "821");

        MvcResult preview = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-r2-dry")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "STAT",
                                  "startTime": "2026-12-20T09:00:00+08:00",
                                  "source": "MANUAL",
                                  "dryRun": true,
                                  "items": [
                                    {
                                      "itemType": "LAB",
                                      "itemCode": "LAB-T3A-R2DRY",
                                      "itemName": "预览检验",
                                      "quantity": 1.000,
                                      "unit": "次",
                                      "unitPrice": 12.00
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status", is("DRAFT")))
                .andReturn();
        JsonNode data = objectMapper.readTree(preview.getResponse().getContentAsString()).path("data");
        OffsetDateTime startTime = OffsetDateTime.parse(data.path("startTime").asText());
        assertThat(startTime.toInstant()).isEqualTo(OffsetDateTime.parse("2026-12-20T01:00:00Z").toInstant());
        assertThat(startTime.getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(data.path("startTime").asText()).doesNotContain("+08");
        assertThat(count("SELECT COUNT(*) FROM inpatient_order WHERE encounter_id = ?", Long.parseLong(encounterId))).isZero();
    }

    @Test
    @DisplayName("D-01 必填字段：source 缺失/空白/非法与 startTime 缺失均返回 400/50001")
    void orderCreateRequiresValidSourceAndStartTime() throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String encounterId = admit(admin, doctor, headNurse, "10001", "R2REQ", "825");
        String items = """
                [{"itemType":"LAB","itemCode":"LAB-R2REQ","itemName":"血常规","quantity":1,"unitPrice":10.00}]
                """;
        List<String> bodies = List.of(
                "{\"orderType\":\"STAT\",\"startTime\":\"2026-12-20T02:00:00Z\",\"items\":" + items + "}",
                "{\"orderType\":\"STAT\",\"startTime\":\"2026-12-20T02:00:00Z\",\"source\":\"  \",\"items\":" + items + "}",
                "{\"orderType\":\"STAT\",\"startTime\":\"2026-12-20T02:00:00Z\",\"source\":\"BAD\",\"items\":" + items + "}",
                "{\"orderType\":\"STAT\",\"source\":\"MANUAL\",\"items\":" + items + "}"
        );
        for (int i = 0; i < bodies.size(); i++) {
            mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                            .header("Authorization", doctor)
                            .header("Idempotency-Key", "idem-t3a-r2-req-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(bodies.get(i)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code", is(50001)));
        }
    }

    @Test
    @DisplayName("待确认过敏原拦截药品校对")
    void pendingAllergenBlocksDrugVerify() throws Exception {
        Prepared prepared = prepare("R2PEND", "822", "注射用青霉素钠", "idem-t3a-r2-pend");
        OrderCommandService local = service(allergies(profile("HAS_ALLERGY", allergen("青霉素", "PENDING"))), staffPort, notificationPort);

        InpatientException error = assertVerifyRejected(local, prepared, "idem-t3a-r2-pend-ver");
        assertThat(error).isInstanceOf(DomainExceptions.StateConflictException.class);
        assertThat(error.getErrorCode()).isEqualTo(ErrorCode.STATE_CONFLICT);
        assertThat(error.getErrorCode().getHttpStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertStillPending(prepared);
    }

    @Test
    @DisplayName("过敏原匹配忽略英文大小写和首尾空格")
    void allergenMatchIgnoresCaseAndSpace() throws Exception {
        Prepared prepared = prepare("R2CASE", "823", "Penicillin Sodium", "idem-t3a-r2-case");
        OrderCommandService local = service(allergies(profile("HAS_ALLERGY", allergen("  penicillin ", "ACTIVE"))), staffPort, notificationPort);

        InpatientException error = assertVerifyRejected(local, prepared, "idem-t3a-r2-case-ver");
        assertThat(error.getErrorCode().getCode()).isEqualTo(50005);
        assertThat(error.getErrorCode().getHttpStatus().value()).isEqualTo(409);
        assertStillPending(prepared);
    }

    @Test
    @DisplayName("过敏查询返回空响应时按外部依赖不可用拒绝")
    void nullAllergyProfileIsUnavailable() throws Exception {
        Prepared prepared = prepare("R2NULL", "824", "氯化钠注射液", "idem-t3a-r2-null");
        OrderCommandService local = service(allergies((AllergyProfile) null), staffPort, notificationPort);

        InpatientException error = assertVerifyRejected(local, prepared, "idem-t3a-r2-null-ver");
        assertThat(error).isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThat(error.getMessage()).isEqualTo("过敏查询返回空响应");
        assertThat(error.getErrorCode()).isEqualTo(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE);
        assertThat(error.getErrorCode().getCode()).isEqualTo(50010);
        assertThat(error.getErrorCode().getHttpStatus()).isEqualTo(HttpStatus.FAILED_DEPENDENCY);
        assertStillPending(prepared);
    }

    @Test
    @DisplayName("写事务内以本地档案复检过敏，预检后新增冲突会回滚校对且不重复调远程")
    void allergyRecheckInsideWriteRollsBack() throws Exception {
        Prepared prepared = prepare("R2RE", "825", "复核用阿司匹林", "idem-t3a-r2-re");
        // 患者 10001 的本地档案为共享种子数据，记录原状以便用例后恢复。
        List<String> previousStatus = jdbcTemplate.queryForList(
                "SELECT allergy_status FROM allergy_profile WHERE patient_id = ?", String.class, 10001L);
        List<Integer> previousVersion = jdbcTemplate.queryForList(
                "SELECT version FROM allergy_profile WHERE patient_id = ?", Integer.class, 10001L);
        List<Timestamp> previousUpdatedAt = jdbcTemplate.queryForList(
                "SELECT updated_at FROM allergy_profile WHERE patient_id = ?", Timestamp.class, 10001L);
        long localAllergyId = 9_300_000_000_000L + Math.abs(System.nanoTime() % 1_000_000_000L);
        AtomicInteger remoteCalls = new AtomicInteger();
        PatientPort patients = allergies((proxy, method, args) -> {
            if (!"getAllergies".equals(method.getName())) {
                return null;
            }
            remoteCalls.incrementAndGet();
            // 远程预检快照为无过敏；预检窗口内、写事务复检前，本地档案新登记待核阿司匹林过敏。
            // 事务内复检须以本地最新事实为准拦截，且不得在事务内再次调远程 Port。
            jdbcTemplate.update(
                    "INSERT INTO allergy_profile (patient_id, allergy_status, version) VALUES (?, ?, 0) "
                            + "ON DUPLICATE KEY UPDATE allergy_status = VALUES(allergy_status)",
                    10001L, "HAS_ALLERGY");
            jdbcTemplate.update(
                    "INSERT INTO patient_allergy "
                            + "(id, patient_id, allergy_type, allergen_name, reaction, severity, source_type, status, recorded_by) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    localAllergyId, 10001L, "DRUG", "阿司匹林", "皮疹", "MODERATE",
                    "STAFF_RECORDED", "PENDING", 2001L);
            return profile("NONE_KNOWN");
        });
        OrderCommandService local = serviceWithLocalAllergyLookup(patients);

        try {
            InpatientException error = assertVerifyRejected(local, prepared, "idem-t3a-r2-re-ver");
            assertThat(remoteCalls).hasValue(1);
            assertThat(error.getErrorCode().getCode()).isEqualTo(50005);
            assertThat(error.getMessage()).contains("过敏史未核实");
            AllergyProfile localProfile = localAllergyLookup.lookup("10001");
            assertThat(localProfile).isNotNull();
            assertThat(localProfile.items())
                    .anySatisfy(item -> {
                        assertThat(item.allergenName()).isEqualTo("阿司匹林");
                        assertThat(item.status()).isEqualTo("PENDING");
                    });
            assertStillPending(prepared);
            assertThat(versionOf(prepared.orderKey)).isEqualTo(prepared.version);
            assertThat(count(
                    "SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND source_type = 'ORDER_ITEM'",
                    prepared.encounterKey)).isZero();
        } finally {
            jdbcTemplate.update("DELETE FROM patient_allergy WHERE id = ?", localAllergyId);
            if (previousStatus.isEmpty()) {
                jdbcTemplate.update("DELETE FROM allergy_profile WHERE patient_id = ?", 10001L);
            } else {
                jdbcTemplate.update(
                        "UPDATE allergy_profile SET allergy_status = ?, version = ?, updated_at = ? WHERE patient_id = ?",
                        previousStatus.get(0), previousVersion.get(0), previousUpdatedAt.get(0), 10001L);
            }
        }
    }

    @Test
    @DisplayName("已排除过敏原不拦截校对")
    void excludedAllergenDoesNotBlockVerify() throws Exception {
        Prepared prepared = prepare("R2EXC", "826", "注射用青霉素钠", "idem-t3a-r2-exc");
        OrderCommandService local = service(allergies(profile("HAS_ALLERGY", allergen("青霉素", "EXCLUDED"))), staffPort, notificationPort);
        // D-03：青霉素需皮试，录入阴性后校对才放行（已排除过敏原本身不拦截）。
        jdbcTemplate.update("UPDATE order_item SET skin_test_result = 'NEGATIVE' WHERE order_id = ?", prepared.orderKey);

        runAs("2011", RoleCode.NURSE, () -> {
            Order saved = local.verify(prepared.orderId, "idem-t3a-r2-exc-ver", new VersionedActionRequest(prepared.version, null));
            assertThat(saved.status()).isEqualTo("ACTIVE");
        });
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("青霉素重度过敏开阿莫西林/头孢曲松：β-内酰胺交叉硬拦截，带确认理由也不放行")
    void severeBetaLactamCrossHardBlocksVerify() throws Exception {
        for (String[] drug : new String[][]{
                {"R2AMOX", "841", "阿莫西林胶囊 0.25g"},
                {"R2CRO", "842", "注射用头孢曲松钠 2g"}}) {
            Prepared prepared = prepare(drug[0], drug[1], drug[2], "idem-t3a-" + drug[0].toLowerCase());
            // 种子过敏单 startTime 为空的存量形态：拦截结论先于开始时间校验。
            jdbcTemplate.update("UPDATE inpatient_order SET start_time = NULL WHERE id = ?", prepared.orderKey);
            OrderCommandService local = service(
                    allergies(profile("HAS_ALLERGY", allergen("青霉素", "CONFIRMED", "SEVERE"))),
                    staffPort, notificationPort);
            InpatientException[] caught = new InpatientException[1];
            runAs("2010", RoleCode.HEAD_NURSE, () -> assertThatThrownBy(() -> local.verify(
                    prepared.orderId, "idem-t3a-" + drug[0].toLowerCase() + "-ver",
                    new VersionedActionRequest(prepared.version, "已与医生核实")))
                    .isInstanceOf(InpatientException.class)
                    .satisfies(error -> caught[0] = (InpatientException) error));
            assertThat(caught[0].getMessage()).contains("过敏硬拦截").contains("β-内酰胺");
            assertStillPending(prepared);
            // 重复住院拦截下，下一轮收治前先关闭本轮住院记录。
            jdbcTemplate.update("UPDATE inpatient_encounter SET status = 'DISCHARGED' WHERE id = ?", prepared.encounterKey);
        }
    }

    @Test
    @DisplayName("中度过敏交叉警告：无确认理由拒绝，填理由后校对通过")
    void moderateCrossRequiresConfirmationReason() throws Exception {
        Prepared prepared = prepare("R2MOD", "843", "注射用头孢曲松钠 2g", "idem-t3a-r2mod");
        OrderCommandService local = service(
                allergies(profile("HAS_ALLERGY", allergen("青霉素", "CONFIRMED", "MODERATE"))),
                staffPort, notificationPort);

        jdbcTemplate.update("UPDATE order_item SET skin_test_result = 'NEGATIVE' WHERE order_id = ?", prepared.orderKey);
        InpatientException error = assertVerifyRejected(local, prepared, "idem-t3a-r2mod-ver1");
        assertThat(error.getMessage()).contains("过敏交叉警告").contains("请填写确认理由");
        assertStillPending(prepared);

        runAs("2010", RoleCode.HEAD_NURSE, () -> {
            Order saved = local.verify(prepared.orderId, "idem-t3a-r2mod-ver2",
                    new VersionedActionRequest(prepared.version, "已与开立医生核实，皮试阴性"));
            assertThat(saved.status()).isEqualTo("ACTIVE");
        });
    }

    @Test
    @DisplayName("非数字护士档案在校对前返回 403/50003")
    void nonNumericNurseIdIsForbidden() throws Exception {
        Prepared prepared = prepare("R2NID", "827", "氯化钠注射液", "idem-t3a-r2-nid");
        StaffPort staff = (StaffPort) Proxy.newProxyInstance(
                StaffPort.class.getClassLoader(),
                new Class<?>[]{StaffPort.class},
                (proxy, method, args) -> {
                    if ("getNurseByUser".equals(method.getName())) {
                        return new StaffPort.NurseIdentity("N-INP", "1001", "INPATIENT", "ACTIVE");
                    }
                    return invoke(staffPort, method, args);
                });
        OrderCommandService local = service(patientPort, staff, notificationPort);

        InpatientException error = assertVerifyRejected(local, prepared, "idem-t3a-r2-nid-ver");
        assertThat(error).isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThat(error.getErrorCode().getCode()).isEqualTo(50003);
        assertThat(error.getErrorCode().getHttpStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(error).isNotInstanceOf(NumberFormatException.class);
        assertStillPending(prepared);
    }

    @Test
    @DisplayName("驳回通知使用护理任务模板并发给开立医生账号")
    void rejectNotifiesNursingTaskTemplate() throws Exception {
        Prepared prepared = prepare("R2NTF", "828", "氯化钠注射液", "idem-t3a-r2-ntf");
        List<Map<String, Object>> sent = new ArrayList<>();
        NotificationPort notifications = capturingNotifications(sent, false);
        OrderCommandService local = service(patientPort, staffPort, notifications);

        runAs("2011", RoleCode.NURSE, () -> {
            Order saved = local.reject(
                    prepared.orderId,
                    "idem-t3a-r2-ntf-rej",
                    new ReasonRequest("请确认是否重复开立", prepared.version, null)
            );
            assertThat(saved.status()).isEqualTo("RETURNED");
        });

        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).get("template")).isEqualTo(NotificationPort.TEMPLATE_NURSING_TASK);
        assertThat(sent.get(0).get("userIds")).isEqualTo(List.of("2001"));
        @SuppressWarnings("unchecked")
        Map<String, String> params = (Map<String, String>) sent.get(0).get("params");
        assertThat(params).containsEntry("orderId", prepared.orderId)
                .containsEntry("status", "RETURNED")
                .containsEntry("action", "ORDER_RETURNED")
                .hasSize(3);
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("RETURNED");
    }

    @Test
    @DisplayName("驳回通知失败不回滚已退回的医嘱")
    void rejectNotificationFailureDoesNotRollBack() throws Exception {
        Prepared prepared = prepare("R2NFL", "829", "氯化钠注射液", "idem-t3a-r2-nfl");
        OrderCommandService local = service(patientPort, staffPort, capturingNotifications(new ArrayList<>(), true));

        runAs("2011", RoleCode.NURSE, () -> {
            Order saved = local.reject(
                    prepared.orderId,
                    "idem-t3a-r2-nfl-rej",
                    new ReasonRequest("通知服务异常仍应退回", prepared.version, null)
            );
            assertThat(saved.status()).isEqualTo("RETURNED");
            assertThat(saved.rejectReason()).isEqualTo("通知服务异常仍应退回");
        });
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("RETURNED");
        assertThat(text("SELECT reject_reason FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("通知服务异常仍应退回");
    }

    @Test
    @DisplayName("已开始的护理任务在停嘱时计划、任务和费用一起保留")
    void inProgressTaskStaysWithPlanAndCharge() throws Exception {
        Prepared prepared = prepare("R2PRG", "830", "T3A进行中药", "idem-t3a-r2-prg");
        verifyByNurse(prepared, "idem-t3a-r2-prg-ver");
        Long planId = jdbcTemplate.queryForObject(
                "SELECT id FROM order_execution_plan WHERE order_id = ? ORDER BY plan_date ASC, sequence_no ASC, id ASC LIMIT 1",
                Long.class,
                prepared.orderKey
        );
        jdbcTemplate.update("UPDATE execution_task SET status = 'IN_PROGRESS' WHERE plan_id = ?", planId);
        long version = versionOf(prepared.orderKey);

        mockMvc.perform(post("/api/inpatient/v1/orders/" + prepared.orderId + "/stop")
                        .header("Authorization", token("2001", RoleCode.RESIDENT))
                        .header("Idempotency-Key", "idem-t3a-r2-prg-stop")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"保留已开始的静脉\",\"version\":" + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("STOPPED")));

        assertThat(text("SELECT status FROM order_execution_plan WHERE id = ?", planId)).isEqualTo("TASK_CREATED");
        assertThat(text("SELECT status FROM execution_task WHERE plan_id = ?", planId)).isEqualTo("IN_PROGRESS");
        assertThat(text("SELECT status FROM inpatient_charge_item WHERE source_type = 'ORDER_ITEM' AND source_id = ?", planId))
                .isEqualTo("UNBILLED");
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ? AND status = 'CANCELLED'", prepared.orderKey)).isEqualTo(3L);
        assertThat(count("SELECT COUNT(*) FROM execution_task t JOIN order_execution_plan p ON t.plan_id = p.id WHERE p.order_id = ? AND t.status = 'CANCELLED'", prepared.orderKey)).isEqualTo(3L);
        assertThat(count("SELECT COUNT(*) FROM inpatient_charge_item c JOIN order_execution_plan p ON c.source_type = 'ORDER_ITEM' AND c.source_id = p.id WHERE p.order_id = ? AND c.status = 'VOID'", prepared.orderKey)).isEqualTo(3L);
    }

    @Test
    @DisplayName("停嘱生效时间早于计划保留，等于或晚于计划作废")
    void stopEffectiveTimeKeepsEarlierPlansOnly() throws Exception {
        Prepared prepared = prepare("R2TIM", "831", "T3A时点药", "idem-t3a-r2-tim");
        verifyByNurse(prepared, "idem-t3a-r2-tim-ver");
        long version = versionOf(prepared.orderKey);

        mockMvc.perform(post("/api/inpatient/v1/orders/" + prepared.orderId + "/stop")
                        .header("Authorization", token("2001", RoleCode.RESIDENT))
                        .header("Idempotency-Key", "idem-t3a-r2-tim-stop")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"从第二顿起停止","effectiveTime":"2026-12-20T09:00:00Z","version":%d}
                                """.formatted(version)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("STOPPED")));

        assertThat(planStatus(prepared.orderKey, LocalDate.parse("2026-12-20"), 1)).isEqualTo("TASK_CREATED");
        assertThat(taskStatus(prepared.orderKey, LocalDate.parse("2026-12-20"), 1)).isEqualTo("PENDING");
        assertThat(chargeStatus(prepared.orderKey, LocalDate.parse("2026-12-20"), 1)).isEqualTo("UNBILLED");
        assertThat(planStatus(prepared.orderKey, LocalDate.parse("2026-12-20"), 2)).isEqualTo("CANCELLED");
        assertThat(taskStatus(prepared.orderKey, LocalDate.parse("2026-12-20"), 2)).isEqualTo("CANCELLED");
        assertThat(chargeStatus(prepared.orderKey, LocalDate.parse("2026-12-20"), 2)).isEqualTo("VOID");
        assertThat(planStatus(prepared.orderKey, LocalDate.parse("2026-12-21"), 1)).isEqualTo("CANCELLED");
        assertThat(planStatus(prepared.orderKey, LocalDate.parse("2026-12-21"), 2)).isEqualTo("CANCELLED");
        assertThat(chargeStatus(prepared.orderKey, LocalDate.parse("2026-12-21"), 1)).isEqualTo("VOID");
        assertThat(chargeStatus(prepared.orderKey, LocalDate.parse("2026-12-21"), 2)).isEqualTo("VOID");
    }

    @Test
    @DisplayName("D-07 重试校对返回原结果，不能重复拆分计划、创建护理任务或计费")
    void verifyReplayKeepsOriginalExecutionChain() throws Exception {
        Prepared p = prepare("R2VRPL", "841", "T3A校对重试", "idem-vrpl");
        verifyByNurse(p, "idem-vrpl-verify");
        var original = executionChain(p);
        long version = versionOf(p.orderKey);

        verifyByNurse(p, "idem-vrpl-verify");
        assertThat(versionOf(p.orderKey)).isEqualTo(version);
        assertThat(executionChain(p)).isEqualTo(original);
    }

    @Test
    @DisplayName("D-05 使用校对前版本停嘱：拒绝过期操作且不取消任务或作废费用")
    void staleStopLeavesVerifiedOrderIntact() throws Exception {
        Prepared p = prepare("R2STAL", "842", "T3A过期停嘱", "idem-stal");
        verifyByNurse(p, "idem-stal-verify");
        var original = executionChain(p);
        long version = versionOf(p.orderKey);
        assertThat(version).isGreaterThan(p.version);

        stopOrder(p, "idem-stal-stop", p.version, "过期操作")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", p.orderKey)).isEqualTo("ACTIVE");
        assertThat(versionOf(p.orderKey)).isEqualTo(version);
        assertThat(executionChain(p)).isEqualTo(original);
    }

    @Test
    @DisplayName("D-05 重试停嘱不重复作废费用，同一幂等键不能改写停嘱原因")
    void stopReplayPreservesCancelledTasksAndVoidedCharges() throws Exception {
        Prepared p = prepare("R2SRPL", "843", "T3A停嘱重试", "idem-srpl");
        verifyByNurse(p, "idem-srpl-verify");
        long version = versionOf(p.orderKey);
        String key = "idem-srpl-stop";
        stopOrder(p, key, version, "调整计划")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("STOPPED")));
        var stopped = executionChain(p);
        assertThat(stopped).allSatisfy(row -> assertThat(row)
                .containsEntry("plan_status", "CANCELLED")
                .containsEntry("task_status", "CANCELLED")
                .containsEntry("charge_status", "VOID"));
        long stoppedVersion = versionOf(p.orderKey);

        stopOrder(p, key, version, "调整计划")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stopReason", is("调整计划")));
        stopOrder(p, key, version, "更改原因")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        assertThat(text("SELECT stop_reason FROM inpatient_order WHERE id = ?", p.orderKey)).isEqualTo("调整计划");
        assertThat(versionOf(p.orderKey)).isEqualTo(stoppedVersion);
        assertThat(executionChain(p)).isEqualTo(stopped);
    }

    private ResultActions stopOrder(
            Prepared p, String key, long version, String reason) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/orders/{id}/stop", p.orderId)
                .header("Authorization", token("2001", RoleCode.RESIDENT))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of(
                        "version", version, "reason", reason, "effectiveTime", "2026-12-20T01:00:00Z"))));
    }

    private List<Map<String, Object>> executionChain(Prepared p) {
        // 两天、每日两次，每个计划都应恰好关联一项任务和一笔费用。
        var rows = jdbcTemplate.queryForList("""
                SELECT p.id AS plan_id, p.status AS plan_status, p.version AS plan_version,
                       t.id AS task_id, t.status AS task_status, t.version AS task_version,
                       c.id AS charge_id, c.status AS charge_status, c.version AS charge_version, c.amount
                FROM order_execution_plan p
                LEFT JOIN execution_task t ON t.plan_id = p.id
                LEFT JOIN inpatient_charge_item c ON c.source_type = 'ORDER_ITEM' AND c.source_id = p.id
                WHERE p.order_id = ? ORDER BY p.id
                """, p.orderKey);
        assertThat(rows).hasSize(4);
        for (String column : List.of("plan_id", "task_id", "charge_id")) {
            assertThat(rows).extracting(row -> row.get(column)).doesNotContainNull().doesNotHaveDuplicates();
        }
        return rows;
    }

    private InpatientException assertVerifyRejected(OrderCommandService local, Prepared prepared, String key) {
        InpatientException[] caught = new InpatientException[1];
        runAs("2011", RoleCode.NURSE, () -> assertThatThrownBy(() -> local.verify(
                prepared.orderId,
                key,
                new VersionedActionRequest(prepared.version, null)
        )).isInstanceOf(InpatientException.class).satisfies(error -> caught[0] = (InpatientException) error));
        return caught[0];
    }

    private void assertStillPending(Prepared prepared) {
        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("PENDING_VERIFY");
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ?", prepared.orderKey)).isZero();
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE encounter_id = ?", prepared.encounterKey)).isZero();
    }

    private void verifyByNurse(Prepared prepared, String key) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/orders/" + prepared.orderId + "/verify")
                        .header("Authorization", token("2011", RoleCode.NURSE))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + prepared.version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")))
                .andExpect(jsonPath("$.data.executionPlans.length()", is(4)));
    }

    private Prepared prepare(String tag, String roomNo, String itemName, String keyPrefix) throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String encounterId = admit(admin, doctor, headNurse, "10001", tag, roomNo);
        MvcResult created = mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-new")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderType": "LONG",
                                  "startTime": "2026-12-20T01:00:00Z",
                                  "source": "MANUAL",
                                  "items": [
                                    {
                                      "itemType": "DRUG",
                                      "itemCode": "DRUG-T3A-%s",
                                      "itemName": "%s",
                                      "quantity": 1.000,
                                      "unit": "瓶",
                                      "unitPrice": 10.00,
                                      "frequencyCode": "BID",
                                      "routeCode": "IVGTT",
                                      "durationDays": 2
                                    }
                                  ]
                                }
                                """.formatted(tag, itemName)))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("orderId").asText();
        mockMvc.perform(post("/api/inpatient/v1/orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", keyPrefix + "-sub")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        return new Prepared(orderId, Long.parseLong(orderId), Long.parseLong(encounterId), versionOf(Long.parseLong(orderId)));
    }

    private String admit(String admin, String doctor, String headNurse, String patientId, String tag, String roomNo) throws Exception {
        MvcResult roomType = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-r2-rt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_T3A_%s","typeName":"复核房","bedCount":1,"dailyFee":80.00,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(roomType.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        MvcResult ward = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-r2-ward-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"W-T3A-%s","wardName":"复核病区","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(ward.getResponse().getContentAsString()).path("data").path("wardId").asText();
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-r2-lay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rooms":[{"roomNo":"%s","roomTypeId":"%s","floorNo":"8F","genderRestriction":"MIXED","isolationLevel":"NONE","beds":[{"bedCode":"%s-01","bedType":"STANDARD","status":"AVAILABLE"}]}]}
                                """.formatted(roomNo, roomTypeId, roomNo)))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, Long.parseLong(wardId), roomNo + "-01");
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-r2-app-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"%s","sourceType":"INTERNAL","targetDepartmentId":"1001","applicantDepartmentId":"1001","admissionReason":"T3A-ORD-%s"}
                                """.formatted(patientId, tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = objectMapper.readTree(application.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-r2-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3a-r2-acc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3a-r2-admit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return encounterId;
    }

    private OrderCommandService service(PatientPort patients, StaffPort staff, NotificationPort notifications) {
        return new OrderCommandService(
                orderMapper,
                itemMapper,
                planMapper,
                taskMapper,
                chargeMapper,
                encounterRepository,
                queries,
                staff,
                patients,
                notifications,
                nursePolicy,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                com.carelink.inpatient.application.discharge.InsuranceSplitService.withDefaults(),
                transactionManager,
                wardRepository,
                doctorAssignmentMapper
        );
    }

    /**
     * 手工组装与 Spring 相同的 Guard，并注入真实 LocalAllergyLookup，
     * 使事务内复检走本地档案（旧兼容构造器手工组装时该字段为空、回退预检结论）。
     */
    private OrderCommandService serviceWithLocalAllergyLookup(PatientPort patients) {
        OrderValidationGuard guard = new OrderValidationGuard(
                patients, chargeMapper, objectMapper, wardRepository, doctorAssignmentMapper, staffPort);
        ReflectionTestUtils.setField(guard, "localAllergies", localAllergyLookup);
        return new OrderCommandService(
                guard,
                new OrderExecutionMaterializer(
                        itemMapper, planMapper, taskMapper, chargeMapper,
                        com.carelink.inpatient.application.discharge.InsuranceSplitService.withDefaults(),
                        sqlSession),
                queries,
                orderMapper,
                itemMapper,
                planMapper,
                encounterRepository,
                notificationPort,
                nursePolicy,
                idempotencyGuard,
                clock,
                transactionManager
        );
    }

    private PatientPort allergies(AllergyProfile profile) {
        return allergies((proxy, method, args) -> "getAllergies".equals(method.getName()) ? profile : null);
    }

    private PatientPort allergies(java.lang.reflect.InvocationHandler custom) {
        return (PatientPort) Proxy.newProxyInstance(
                PatientPort.class.getClassLoader(),
                new Class<?>[]{PatientPort.class},
                (proxy, method, args) -> {
                    if ("getAllergies".equals(method.getName())) {
                        return custom.invoke(proxy, method, args);
                    }
                    return invoke(patientPort, method, args);
                });
    }

    private static NotificationPort capturingNotifications(List<Map<String, Object>> sent, boolean fail) {
        return new NotificationPort() {
            @Override
            public NotificationBatchResult sendBatch(
                    List<String> userIds,
                    String templateCode,
                    Map<String, String> params,
                    String bizType,
                    String bizId,
                    String idempotencyKey
            ) {
                sent.add(Map.of(
                        "userIds", List.copyOf(userIds),
                        "template", templateCode,
                        "params", Map.copyOf(params),
                        "bizType", bizType,
                        "bizId", bizId
                ));
                if (fail) {
                    throw new DomainExceptions.ExternalServiceException("通知服务暂不可用");
                }
                return new NotificationBatchResult(userIds.size(), List.of());
            }
        };
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) {
        if (method.getDeclaringClass() == Object.class) {
            try {
                return args == null ? method.invoke(target) : method.invoke(target, args);
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(ex);
            }
        }
        try {
            return args == null ? method.invoke(target) : method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static AllergyProfile profile(String status, AllergyItem... items) {
        return new AllergyProfile(status, List.of(items));
    }

    private static AllergyItem allergen(String name, String status) {
        return new AllergyItem("ALG-R2", "DRUG", name, "皮疹", "MODERATE", "CLINICAL", status);
    }

    private static AllergyItem allergen(String name, String status, String severity) {
        return new AllergyItem("ALG-R2", "DRUG", name, "皮疹", severity, "CLINICAL", status);
    }

    private void deleteApplication(long applicationId) {
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_encounter WHERE application_id = ?", Long.class, applicationId
        ).forEach(encounterId -> {
            jdbcTemplate.queryForList(
                    "SELECT id FROM inpatient_order WHERE encounter_id = ?", Long.class, encounterId
            ).forEach(orderId -> {
                List<Long> planIds = jdbcTemplate.queryForList(
                        "SELECT id FROM order_execution_plan WHERE order_id = ?", Long.class, orderId);
                for (Long planId : planIds) {
                    jdbcTemplate.update("DELETE FROM execution_task WHERE plan_id = ?", planId);
                    jdbcTemplate.update(
                            "DELETE FROM inpatient_charge_item WHERE source_type = 'ORDER_ITEM' AND source_id = ?",
                            planId
                    );
                }
                jdbcTemplate.update("DELETE FROM order_execution_plan WHERE order_id = ?", orderId);
                jdbcTemplate.update("DELETE FROM order_item WHERE order_id = ?", orderId);
                jdbcTemplate.update("DELETE FROM inpatient_order WHERE id = ?", orderId);
            });
            jdbcTemplate.update("DELETE FROM inpatient_charge_item WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM execution_task WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("UPDATE bed SET current_encounter_id = NULL WHERE current_encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM bed_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM doctor_assignment WHERE encounter_id = ?", encounterId);
            jdbcTemplate.update("DELETE FROM inpatient_encounter WHERE id = ?", encounterId);
        });
        jdbcTemplate.update("DELETE FROM inpatient_application WHERE id = ?", applicationId);
    }

    private void runAs(String userId, RoleCode role, Runnable action) {
        AuthenticatedActor actor = new AuthenticatedActor(
                userId, role.name().toLowerCase(), Set.of(role), Set.of("W01"), "1001", "JWT");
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

    private long versionOf(long orderId) {
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_order WHERE id = ?", Integer.class, orderId);
        return version == null ? 0L : version.longValue();
    }

    private Long count(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, Long.class, id);
    }

    private String text(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, String.class, id);
    }

    private String planStatus(long orderId, LocalDate planDate, int sequenceNo) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM order_execution_plan WHERE order_id = ? AND plan_date = ? AND sequence_no = ?",
                String.class,
                orderId,
                planDate,
                sequenceNo
        );
    }

    private String taskStatus(long orderId, LocalDate planDate, int sequenceNo) {
        return jdbcTemplate.queryForObject(
                """
                SELECT t.status FROM execution_task t
                JOIN order_execution_plan p ON t.plan_id = p.id
                WHERE p.order_id = ? AND p.plan_date = ? AND p.sequence_no = ?
                """,
                String.class,
                orderId,
                planDate,
                sequenceNo
        );
    }

    private String chargeStatus(long orderId, LocalDate planDate, int sequenceNo) {
        return jdbcTemplate.queryForObject(
                """
                SELECT c.status FROM inpatient_charge_item c
                JOIN order_execution_plan p ON c.source_type = 'ORDER_ITEM' AND c.source_id = p.id
                WHERE p.order_id = ? AND p.plan_date = ? AND p.sequence_no = ?
                """,
                String.class,
                orderId,
                planDate,
                sequenceNo
        );
    }

    private record Prepared(String orderId, long orderKey, long encounterKey, long version) {
    }
}
