package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderModels.OrderStopRequest;
import com.carelink.inpatient.application.order.OrderModels.VersionedActionRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.service.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 校对和停嘱写到一半失败时整笔回滚。通知失败不回滚已提交的校对。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrderWriteAtomicityTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private WardMapper wardMapper;
    @Autowired private DoctorAssignmentMapper doctorAssignmentMapper;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private InpatientOrderMapper orderMapper;
    @Autowired private OrderItemMapper itemMapper;
    @Autowired private OrderExecutionPlanMapper planMapper;
    @Autowired private ExecutionTaskMapper taskMapper;
    @Autowired private InpatientChargeItemMapper chargeMapper;
    @Autowired private InpatientEncounterMapper encounterMapper;
    @Autowired private OrderQueryService queries;
    @Autowired private StaffPort staffPort;
    @Autowired private PatientPort patientPort;
    @Autowired private NotificationPort notificationPort;
    @Autowired private InpatientNursePolicy nursePolicy;
    @Autowired private IdempotencyGuard idempotencyGuard;
    @Autowired private org.apache.ibatis.session.SqlSession sqlSession;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbcTemplate.queryForList(
                "SELECT id FROM inpatient_application WHERE admission_reason LIKE 'T3A-ORD-%'",
                Long.class
        ).forEach(this::deleteApplication);
        List<Long> wardIds = jdbcTemplate.queryForList(
                "SELECT id FROM ward WHERE ward_code LIKE 'W-T3A-%'", Long.class);
        for (Long wardId : wardIds) {
            jdbcTemplate.update("DELETE FROM bed WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM room WHERE ward_id = ?", wardId);
            jdbcTemplate.update("DELETE FROM ward WHERE id = ?", wardId);
        }
        jdbcTemplate.update("DELETE FROM room_type WHERE type_code LIKE 'RT_T3A_%'");
    }

    @Test
    @DisplayName("D-07 校对写入计划时失败，医嘱仍为待校对且不留计划、任务和费用")
    void verifyRollsBackPlansTasksAndCharges() throws Exception {
        Prepared prepared = prepare("VER", "811", "T3A原子校对药", "idem-t3a-ver");
        OrderCommandService local = service(failingPlans(planMapper, "insert", "模拟校对写入失败"), notificationPort);
        runAs("2011", RoleCode.NURSE, () -> assertThatThrownBy(() -> local.verify(
                prepared.orderId,
                "idem-t3a-ver-fail",
                new VersionedActionRequest(prepared.version, null)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟校对写入失败"));

        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("PENDING_VERIFY");
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ?", prepared.orderKey)).isZero();
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE encounter_id = ? AND title = 'T3A原子校对药'", prepared.encounterKey)).isZero();
        assertThat(count("SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND item_name = 'T3A原子校对药'", prepared.encounterKey)).isZero();
    }

    @Test
    @DisplayName("D-05 停嘱写入计划时失败，计划、任务和费用保持原状")
    void stopRollsBackPlansTasksAndCharges() throws Exception {
        Prepared prepared = prepare("STOP", "812", "T3A原子停嘱药", "idem-t3a-stop");
        mockMvc.perform(post("/api/inpatient/v1/orders/" + prepared.orderId + "/verify")
                        .header("Authorization", token("2011", RoleCode.NURSE))
                        .header("Idempotency-Key", "idem-t3a-stop-ver")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + prepared.version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("ACTIVE")));
        long activeVersion = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_order WHERE id = ?", Integer.class, prepared.orderKey).longValue();
        int plansBefore = count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ? AND status = 'TASK_CREATED'", prepared.orderKey).intValue();
        assertThat(plansBefore).isEqualTo(4);

        OrderCommandService local = service(failingPlans(planMapper, "updateById", "模拟停嘱写入失败"), notificationPort);
        runAs("2001", RoleCode.RESIDENT, () -> assertThatThrownBy(() -> local.stop(
                prepared.orderId,
                "idem-t3a-stop-fail",
                new OrderStopRequest("病情变化停止", null, activeVersion)
        )).isInstanceOf(IllegalStateException.class).hasMessage("模拟停嘱写入失败"));

        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ? AND status = 'CANCELLED'", prepared.orderKey)).isZero();
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ? AND status = 'TASK_CREATED'", prepared.orderKey)).isEqualTo(4L);
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE encounter_id = ? AND title = 'T3A原子停嘱药' AND status = 'PENDING'", prepared.encounterKey)).isEqualTo(4L);
        assertThat(count("SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND item_name = 'T3A原子停嘱药' AND status = 'UNBILLED'", prepared.encounterKey)).isEqualTo(4L);
        assertThat(count("SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND item_name = 'T3A原子停嘱药' AND status = 'REFUND_PENDING'", prepared.encounterKey)).isZero();
    }

    @Test
    @DisplayName("COM-10 通知失败不回滚已经生效的校对")
    void notificationFailureDoesNotRollBackVerify() throws Exception {
        Prepared prepared = prepare("NOTE", "813", "T3A原子通知药", "idem-t3a-note");
        OrderCommandService local = service(planMapper, failingNotifications());
        runAs("2011", RoleCode.NURSE, () -> {
            Order saved = local.verify(
                    prepared.orderId,
                    "idem-t3a-note-ver",
                    new VersionedActionRequest(prepared.version, null)
            );
            assertThat(saved.status()).isEqualTo("ACTIVE");
            assertThat(saved.executionPlans()).hasSize(4);
        });

        assertThat(text("SELECT status FROM inpatient_order WHERE id = ?", prepared.orderKey)).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM order_execution_plan WHERE order_id = ?", prepared.orderKey)).isEqualTo(4L);
        assertThat(count("SELECT COUNT(*) FROM execution_task WHERE encounter_id = ? AND title = 'T3A原子通知药'", prepared.encounterKey)).isEqualTo(4L);
        assertThat(count("SELECT COUNT(*) FROM inpatient_charge_item WHERE encounter_id = ? AND item_name = 'T3A原子通知药' AND status = 'UNBILLED'", prepared.encounterKey)).isEqualTo(4L);
    }

    private Prepared prepare(String tag, String roomNo, String itemName, String keyPrefix) throws Exception {
        String admin = token("9001", RoleCode.ADMIN);
        String doctor = token("2001", RoleCode.RESIDENT);
        String headNurse = token("2010", RoleCode.HEAD_NURSE);
        String encounterId = admit(admin, doctor, headNurse, tag, roomNo);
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
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM inpatient_order WHERE id = ?", Integer.class, Long.parseLong(orderId));
        return new Prepared(orderId, Long.parseLong(orderId), Long.parseLong(encounterId), version.longValue());
    }

    private String admit(String admin, String doctor, String headNurse, String tag, String roomNo) throws Exception {
        MvcResult roomType = mockMvc.perform(post("/api/inpatient/v1/config/room-types")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-art-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"typeCode":"RT_T3A_%s","typeName":"原子房","bedCount":1,"dailyFee":80.00,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String roomTypeId = objectMapper.readTree(roomType.getResponse().getContentAsString()).path("data").path("roomTypeId").asText();
        MvcResult ward = mockMvc.perform(post("/api/inpatient/v1/config/wards")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-award-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"wardCode":"W-T3A-%s","wardName":"原子病区","departmentId":"1001","genderPolicy":"MIXED","isolationSupported":false,"status":"ACTIVE"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String wardId = objectMapper.readTree(ward.getResponse().getContentAsString()).path("data").path("wardId").asText();
        mockMvc.perform(put("/api/inpatient/v1/config/wards/" + wardId + "/layout")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "idem-t3a-alay-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rooms":[{"roomNo":"%s","roomTypeId":"%s","floorNo":"8F","genderRestriction":"MIXED","isolationLevel":"NONE","beds":[{"bedCode":"%s-01","bedType":"STANDARD","status":"AVAILABLE"}]}]}
                                """.formatted(roomNo, roomTypeId, roomNo)))
                .andExpect(status().isOk());
        Long bedId = jdbcTemplate.queryForObject(
                "SELECT id FROM bed WHERE ward_id = ? AND bed_no = ?", Long.class, Long.parseLong(wardId), roomNo + "-01");
        MvcResult application = mockMvc.perform(post("/api/inpatient/v1/admission-applications")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-aapp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientId":"10001","sourceType":"INTERNAL","targetDepartmentId":"1001","applicantDepartmentId":"1001","admissionReason":"T3A-ORD-%s"}
                                """.formatted(tag)))
                .andExpect(status().isCreated())
                .andReturn();
        String applicationId = objectMapper.readTree(application.getResponse().getContentAsString()).path("data").path("applicationId").asText();
        mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-t3a-asub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
        MvcResult accepted = mockMvc.perform(post("/api/inpatient/v1/admission-applications/" + applicationId + "/accept")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3a-aacc-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetWardId\":\"" + wardId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String encounterId = objectMapper.readTree(accepted.getResponse().getContentAsString()).path("data").path("encounterId").asText();
        mockMvc.perform(post("/api/inpatient/v1/encounters/" + encounterId + "/admit")
                        .header("Authorization", headNurse)
                        .header("Idempotency-Key", "idem-t3a-aadmit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bedId\":\"" + bedId + "\"}"))
                .andExpect(status().isOk());
        return encounterId;
    }

    private OrderCommandService service(OrderExecutionPlanMapper plans, NotificationPort notifications) {
        return new OrderCommandService(
                orderMapper,
                itemMapper,
                plans,
                taskMapper,
                chargeMapper,
                encounterMapper,
                queries,
                staffPort,
                patientPort,
                notifications,
                nursePolicy,
                idempotencyGuard,
                objectMapper,
                sqlSession,
                clock,
                com.carelink.inpatient.application.discharge.InsuranceSplitService.withDefaults(),
                transactionManager,
                wardMapper,
                doctorAssignmentMapper
        );
    }

    private static OrderExecutionPlanMapper failingPlans(OrderExecutionPlanMapper delegate, String methodName, String message) {
        return (OrderExecutionPlanMapper) Proxy.newProxyInstance(
                OrderExecutionPlanMapper.class.getClassLoader(),
                new Class<?>[]{OrderExecutionPlanMapper.class},
                (proxy, method, args) -> {
                    if (methodName.equals(method.getName())) {
                        throw new IllegalStateException(message);
                    }
                    try {
                        return args == null ? method.invoke(delegate) : method.invoke(delegate, args);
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

    private static NotificationPort failingNotifications() {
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
                throw new DomainExceptions.ExternalServiceException("通知服务暂不可用");
            }
        };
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

    private Long count(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, Long.class, id);
    }

    private String text(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, String.class, id);
    }

    private record Prepared(String orderId, long orderKey, long encounterKey, long version) {
    }
}
