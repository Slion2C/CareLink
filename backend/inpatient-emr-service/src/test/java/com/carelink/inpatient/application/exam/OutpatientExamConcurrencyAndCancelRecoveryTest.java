package com.carelink.inpatient.application.exam;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubBillingPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 7B-2 application/exam 回归测试：并发签到与撤销异常恢复（PAY-C04 关单失败、
 * LI-EXAM-05 拒绝停止、PAY-C03 退款失败保留 STOPPED 后重试）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientExamConcurrencyAndCancelRecoveryTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private BillingPort billingPort;
    @Autowired private LiExamPort liExamPort;
    @Autowired private OutpatientPort outpatientPort;

    private final List<Long> createdOrderIds = new ArrayList<>();

    @BeforeEach
    void resetStubs() {
        if (outpatientPort instanceof StubOutpatientPort stub) {
            stub.resetQueueForDate(LocalDate.now(ZoneId.of("Asia/Shanghai")));
        }
        if (liExamPort instanceof StubLiExamPort stub) {
            stub.reset();
        }
    }

    @AfterEach
    void cleanup() {
        for (Long orderId : createdOrderIds) {
            jdbcTemplate.update("DELETE FROM exam_check_in WHERE exam_order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM exam_request WHERE exam_order_id = ?", orderId);
            jdbcTemplate.update("DELETE FROM exam_order WHERE id = ?", orderId);
        }
        createdOrderIds.clear();
        if (liExamPort instanceof StubLiExamPort stub) {
            stub.reset();
        }
    }

    private String tag() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    private String token(String userId, RoleCode role) {
        return token(userId, role, Set.of());
    }

    private String token(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT ? Set.of() : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private JsonNode createTwoItemOrder(String doctorToken, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "cr-create-two-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "胸闷待查",
                                  "items": [
                                    {
                                      "medicalTechnologyId": "36",
                                      "examType": "CHECK",
                                      "requestInfo": "常规心电图",
                                      "quantity": 1
                                    },
                                    {
                                      "medicalTechnologyId": "21",
                                      "examType": "INSPECTION",
                                      "requestInfo": "排查感染",
                                      "quantity": 1
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        createdOrderIds.add(Long.parseLong(data.path("examOrderId").asText()));
        return data;
    }

    private JsonNode createSingleOrder(String doctorToken, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "cr-create-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "胸闷待查",
                                  "items": [
                                    {
                                      "medicalTechnologyId": "36",
                                      "examType": "CHECK",
                                      "requestInfo": "常规心电图",
                                      "quantity": 1
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        createdOrderIds.add(Long.parseLong(data.path("examOrderId").asText()));
        return data;
    }

    private String submitOrder(String doctorToken, String orderId, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "cr-submit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("payOrderNo").asText();
    }

    private void syncPaid(String doctorToken, String orderId, String tag) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "cr-sync-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
    }

    @Test
    @DisplayName("并发签到：两个不同幂等键并发签到同一分项仅一个 200、一个 409/50005，exam_check_in 仅 1 行")
    void concurrentCheckInHasSingleWinner() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String patientSelf = token("10001", RoleCode.PATIENT);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);

        int threads = 2;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<MvcResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                                    .header("Authorization", patientSelf)
                                    .header("Idempotency-Key", "cr-conc-chk-" + tag + "-" + index))
                            .andReturn();
                }));
            }
            int success = 0;
            int conflict = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(20, TimeUnit.SECONDS);
                int status = result.getResponse().getStatus();
                if (status == 200) {
                    success++;
                } else if (status == 409) {
                    JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(root.path("code").asInt()).isEqualTo(ErrorCode.STATE_CONFLICT.getCode());
                    conflict++;
                } else {
                    throw new AssertionError("并发签到返回了非预期状态: " + status + " body="
                            + result.getResponse().getContentAsString());
                }
            }
            assertThat(success).isEqualTo(1);
            assertThat(conflict).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        Integer checkInCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM exam_check_in WHERE exam_request_id = ?",
                Integer.class, Long.parseLong(reqId));
        assertThat(checkInCount).isEqualTo(1);
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].checkInStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.items[0].examState", is("CHECKED_IN")));
    }

    @Test
    @DisplayName("撤销恢复（PAY-C04 关单失败）：已付未同步时撤销 409，cancelState 回滚 NONE 且不标 CLOSED，随后可同步并撤销")
    void cancelClosePayFailureRestoresNoneAndAllowsRecovery() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        // 患者已支付但本地尚未同步，本地仍 PENDING_PAYMENT
        ((StubBillingPort) billingPort).markPaid(payNo);

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-can-closefail-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"reason\":\"未付取消\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("NONE")))
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")))
                .andExpect(jsonPath("$.data.items[0].examState", is("PENDING_PAY")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("PAID");

        // 恢复后正常同步缴费并可再次撤销退款
        syncPaid(doctor, orderId, tag);

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-can-closefail-after-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"患者放弃\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("REFUNDED")))
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("撤销恢复（LI-EXAM-05 拒绝停止）：409 且恢复 NONE 不退款，解除拒绝后同版本重试成功退款")
    void cancelLiRejectRestoresNoneAndRetrySucceeds() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);
        ((StubLiExamPort) liExamPort).markCancelRejected(orderId);

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-can-lireject-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"执行中尝试取消\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("NONE")))
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("PAID");

        ((StubLiExamPort) liExamPort).reset();
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-can-lireject-retry-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"重试取消\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("REFUNDED")))
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.items[0].examState", is("CANCELLED")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("撤销恢复（PAY-C03 退款失败）：424 且保留 cancelState=STOPPED 不退回 NONE，同版本重试退款成功")
    void cancelRefundFailureKeepsStoppedAndRetrySucceeds() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);
        ((StubBillingPort) billingPort).failNextRefundOnce(payNo);

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-can-refundfail-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"患者放弃\"}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("STOPPED")))
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.items[0].examState", is("PAID")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("PAID");

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-can-refundfail-retry-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"患者放弃\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("REFUNDED")))
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.items[0].examState", is("CANCELLED")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("并发回写最后两项 DONE：最终 allDone=true 且 adviceStatus=READY")
    void concurrentExecutionOfLastTwoItemsSetsAllDone() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String liWrite = token("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = tag();
        JsonNode order = createTwoItemOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String req1 = order.path("items").get(0).path("examRequestId").asText();
        String req2 = order.path("items").get(1).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);
        for (int i = 0; i < 2; i++) {
            String reqId = i == 0 ? req1 : req2;
            mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                            .header("Authorization", doctor)
                            .header("Idempotency-Key", "cr-conc-chk2-" + tag + "-" + i))
                    .andExpect(status().isOk());
        }
        int threads = 2;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        java.util.List<Future<MvcResult>> futures = new java.util.ArrayList<>();
        try {
            String[] reqIds = {req1, req2};
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqIds[index] + "/execution")
                                    .header("Authorization", liWrite)
                                    .header("Idempotency-Key", "cr-conc-done-" + tag + "-" + index)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {
                                              "examState": "DONE",
                                              "examResult": "结果-%d",
                                              "resultFileId": "91%02d",
                                              "finishTime": "2026-12-21T16:30:00+08:00",
                                              "executorDoctorId": "33"
                                            }
                                            """.formatted(index, index)))
                            .andReturn();
                }));
            }
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(20, TimeUnit.SECONDS);
                assertThat(result.getResponse().getStatus()).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("READY")))
                .andExpect(jsonPath("$.data.items[0].examState", is("DONE")))
                .andExpect(jsonPath("$.data.items[1].examState", is("DONE")));
    }

    @Test
    @DisplayName("sync-payment 与 SH-EXAM-06 并发交错：最终状态一致，绝不出现 CANCELLED/REFUNDED 但李组存在未撤销任务")
    void syncPaymentAndCancelConcurrentLeaveNoLiveLiTask() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);
        // 清空本地桩李组状态，强制本次并发中的 sync 重新推送 LI-EXAM-01，暴露顺序问题。
        ((StubLiExamPort) liExamPort).reset();

        int threads = 2;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Future<MvcResult> syncFuture;
        Future<MvcResult> cancelFuture;
        try {
            syncFuture = pool.submit(() -> {
                barrier.await();
                return mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                                .header("Authorization", doctor)
                                .header("Idempotency-Key", "cr-race-sync-" + tag))
                        .andReturn();
            });
            cancelFuture = pool.submit(() -> {
                barrier.await();
                return mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                                .header("Authorization", doctor)
                                .header("Idempotency-Key", "cr-race-cancel-" + tag)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"version\":2,\"reason\":\"并发撤销\"}"))
                        .andReturn();
            });
            MvcResult syncResult = syncFuture.get(20, TimeUnit.SECONDS);
            MvcResult cancelResult = cancelFuture.get(20, TimeUnit.SECONDS);
            int syncStatus = syncResult.getResponse().getStatus();
            assertThat(syncStatus).isIn(200, 409);
            if (syncStatus == 409) {
                JsonNode syncBody = objectMapper.readTree(syncResult.getResponse().getContentAsString());
                assertThat(syncBody.path("code").asInt()).isEqualTo(ErrorCode.STATE_CONFLICT.getCode());
            }
            assertThat(cancelResult.getResponse().getStatus()).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.payStatus", is("REFUNDED")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("REFUNDED");
        try {
            LiExamPort.LiExamRequestResult result = liExamPort.getExamRequestResult(reqId);
            assertThat(result.examState()).isEqualTo("CANCELLED");
            assertThat(result.pending()).isFalse();
        } catch (com.carelink.inpatient.domain.exception.DomainExceptions.ResourceNotFoundException ignored) {
            // 撤销先于推送完成时应在推送前被门禁拦截，李组不应有任务记录。
        }
    }

    @Test
    @DisplayName("REQUESTED 独占门禁：在途撤销期间再次撤销、同步、签到、回写全部 409/50005")
    void requestedCancelStateBlocksAllWrites() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String liWrite = token("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);

        jdbcTemplate.update("UPDATE exam_order SET cancel_state = 'REQUESTED' WHERE id = ?", Long.parseLong(orderId));

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-req-can-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"并发撤销\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-req-sync-" + tag))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "cr-req-chk-" + tag))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "cr-req-exec-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("REQUESTED")))
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
    }
}
