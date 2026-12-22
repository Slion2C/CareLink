package com.carelink.inpatient.application.exam;

import com.carelink.inpatient.domain.exception.DomainExceptions;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 7B-2 审查修复回归：PAY-C02/PAY-C03/PAY-C04 响应全字段核验、
 * PAY-C01 SUBMITTING 孤儿单恢复与关闭、并发撤销 REQUESTED 门禁。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientExamBillingSafetyRegressionTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @SpyBean private BillingPort billingPort;
    @Autowired private LiExamPort liExamPort;
    @Autowired private OutpatientPort outpatientPort;

    private final List<Long> createdOrderIds = new ArrayList<>();

    @BeforeEach
    void resetAll() {
        Mockito.reset(billingPort);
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
        Mockito.reset(billingPort);
        if (liExamPort instanceof StubLiExamPort stub) {
            stub.reset();
        }
    }

    private String tag() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    private String token(String userId, RoleCode role) {
        Set<String> wards = role == RoleCode.PATIENT ? Set.of() : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT"),
                Duration.ofMinutes(30)
        );
    }

    private JsonNode createSingleOrder(String doctorToken, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "bs-create-" + tag)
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

    private MvcResult trySubmit(String doctorToken, String orderId, String key, String payerUserId) throws Exception {
        return mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"" + payerUserId + "\"}"))
                .andReturn();
    }

    private String submitOrder(String doctorToken, String orderId, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "bs-submit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("payOrderNo").asText();
    }

    private void markPaid(String payOrderNo) {
        ((StubBillingPort) billingPort).markPaid(payOrderNo);
    }

    private void syncPaid(String doctorToken, String orderId, String tag) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "bs-sync-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
    }

    @Test
    @DisplayName("PAY-C02 全字段核验：错单号/错金额/实付不足/已退款/存在退款单号/退款金额为空均 409 且不落盘 PAID")
    void payC02FieldMismatchFailsClosedWithoutPersistingPaid() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        markPaid(payNo);
        BillingPort.PayOrderStatusView valid = billingPort.queryPayOrder(payNo);

        List<BillingPort.PayOrderStatusView> corrupted = List.of(
                new BillingPort.PayOrderStatusView("PAY-WRONG", valid.bizType(), valid.bizOrderNo(),
                        valid.patientId(), valid.amount(), valid.paidAmount(), valid.refundedAmount(),
                        valid.status(), valid.paidAt(), valid.transactionNo(), valid.refundNo()),
                new BillingPort.PayOrderStatusView(valid.payOrderNo(), valid.bizType(), valid.bizOrderNo(),
                        valid.patientId(), new BigDecimal("45.01"), valid.paidAmount(), valid.refundedAmount(),
                        valid.status(), valid.paidAt(), valid.transactionNo(), valid.refundNo()),
                new BillingPort.PayOrderStatusView(valid.payOrderNo(), valid.bizType(), valid.bizOrderNo(),
                        valid.patientId(), valid.amount(), new BigDecimal("44.99"), valid.refundedAmount(),
                        valid.status(), valid.paidAt(), valid.transactionNo(), valid.refundNo()),
                new BillingPort.PayOrderStatusView(valid.payOrderNo(), valid.bizType(), valid.bizOrderNo(),
                        valid.patientId(), valid.amount(), valid.paidAmount(), new BigDecimal("1.00"),
                        valid.status(), valid.paidAt(), valid.transactionNo(), "RF-SOME"),
                new BillingPort.PayOrderStatusView(valid.payOrderNo(), valid.bizType(), valid.bizOrderNo(),
                        valid.patientId(), valid.amount(), valid.paidAmount(), BigDecimal.ZERO,
                        valid.status(), valid.paidAt(), valid.transactionNo(), "RF-ONLY"),
                new BillingPort.PayOrderStatusView(valid.payOrderNo(), valid.bizType(), valid.bizOrderNo(),
                        valid.patientId(), valid.amount(), valid.paidAmount(), null,
                        valid.status(), valid.paidAt(), valid.transactionNo(), valid.refundNo())
        );
        for (int i = 0; i < corrupted.size(); i++) {
            doReturn(corrupted.get(i)).when(billingPort).queryPayOrder(payNo);
            mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                            .header("Authorization", doctor)
                            .header("Idempotency-Key", "bs-payc02-bad-" + tag + "-" + i))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
            mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                            .header("Authorization", doctor))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")))
                    .andExpect(jsonPath("$.data.version", is(1)))
                    .andExpect(jsonPath("$.data.items[0].examState", is("PENDING_PAY")));
            assertThatThrownBy(() -> liExamPort.getExamRequestResult(reqId))
                    .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        }

        doCallRealMethod().when(billingPort).queryPayOrder(payNo);
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "bs-payc02-good-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
        assertThat(liExamPort.getExamRequestResult(reqId).pending()).isTrue();
    }

    @Test
    @DisplayName("PAY-C01 响应丢失保留 SUBMITTING：异账号恢复 409，原账号重调 SH-EXAM-02 复用同远端单恢复成功")
    void payC01ResponseLostKeepsSubmittingAndRetrySubmitRecovers() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicReference<BillingPort.PayOrderView> remoteCreated = new AtomicReference<>();
        doAnswer(invocation -> {
            BillingPort.PayOrderView view = (BillingPort.PayOrderView) invocation.callRealMethod();
            remoteCreated.set(view);
            if (first.compareAndSet(true, false)) {
                throw new DomainExceptions.ExternalServiceException("模拟 PAY-C01 响应丢失");
            }
            return view;
        }).when(billingPort).createPayOrder(any(), any());

        MvcResult lost = trySubmit(doctor, orderId, "bs-lost-sub-" + tag, "10001");
        assertThat(lost.getResponse().getStatus()).isEqualTo(424);
        assertThat(objectMapper.readTree(lost.getResponse().getContentAsString()).path("code").asInt())
                .isEqualTo(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode());
        assertThat(remoteCreated.get()).isNotNull();

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("SUBMITTING")))
                .andExpect(jsonPath("$.data.payerUserId", is("10001")))
                .andExpect(jsonPath("$.data.payOrderNo", nullValue()))
                .andExpect(jsonPath("$.data.version", is(0)))
                .andExpect(jsonPath("$.data.items[0].examState", is("OPENED")));

        // 恢复重入 payerUserId 不一致 -> 409/50005，且不清除 SUBMITTING
        MvcResult mismatch = trySubmit(doctor, orderId, "bs-lost-sub-mismatch-" + tag, "10002");
        assertThat(mismatch.getResponse().getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(mismatch.getResponse().getContentAsString()).path("code").asInt())
                .isEqualTo(ErrorCode.STATE_CONFLICT.getCode());
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("SUBMITTING")))
                .andExpect(jsonPath("$.data.payerUserId", is("10001")));

        // 同确定性键重调 PAY-C01 取回原单并最终落盘 PENDING_PAYMENT，version 0 -> 1
        MvcResult retried = trySubmit(doctor, orderId, "bs-lost-sub-retry-" + tag, "10001");
        assertThat(retried.getResponse().getStatus()).isEqualTo(200);
        JsonNode retriedData = objectMapper.readTree(retried.getResponse().getContentAsString()).path("data");
        assertThat(retriedData.path("payOrderNo").asText()).isEqualTo(remoteCreated.get().payOrderNo());
        assertThat(retriedData.path("payStatus").asText()).isEqualTo("PENDING_PAYMENT");
        assertThat(retriedData.path("version").asInt()).isEqualTo(1);
        assertThat(retriedData.path("items").get(0).path("examState").asText()).isEqualTo("PENDING_PAY");
    }

    @Test
    @DisplayName("PAY-C01 响应丢失后 SH-EXAM-06 回收：远端不可用 424 不假取消，恢复后调 PAY-C04 关闭远端单不留孤儿")
    void payC01ResponseLostThenCancelRecoversAndClosesRemoteOrder() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        AtomicReference<BillingPort.PayOrderView> remoteCreated = new AtomicReference<>();
        doAnswer(invocation -> {
            BillingPort.PayOrderView view = (BillingPort.PayOrderView) invocation.callRealMethod();
            remoteCreated.set(view);
            throw new DomainExceptions.ExternalServiceException("模拟 PAY-C01 响应丢失");
        }).when(billingPort).createPayOrder(any(), any());

        MvcResult lost = trySubmit(doctor, orderId, "bs-lost-can-sub-" + tag, "10001");
        assertThat(lost.getResponse().getStatus()).isEqualTo(424);
        String remotePayNo = remoteCreated.get().payOrderNo();

        // 回收时 PAY-C01 仍不可用 -> 424，本地保持 SUBMITTING 不假取消
        doThrow(new DomainExceptions.ExternalServiceException("PAY-C01 暂不可用"))
                .when(billingPort).createPayOrder(any(), any());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "bs-lost-can-fail-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"reason\":\"患者取消\"}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("SUBMITTING")))
                .andExpect(jsonPath("$.data.cancelState", is("NONE")))
                .andExpect(jsonPath("$.data.payOrderNo", nullValue()))
                .andExpect(jsonPath("$.data.version", is(0)));
        assertThat(billingPort.queryPayOrder(remotePayNo).status()).isEqualTo("PENDING_PAYMENT");

        // 恢复后 SH-EXAM-06 用同一确定性键取回远端单，落盘后走 PAY-C04 关闭，不留孤儿单
        doCallRealMethod().when(billingPort).createPayOrder(any(), any());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "bs-lost-can-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"reason\":\"患者取消\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payOrderNo", is(remotePayNo)))
                .andExpect(jsonPath("$.data.payStatus", is("CLOSED")))
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.items[0].examState", is("CANCELLED")));
        assertThat(billingPort.queryPayOrder(remotePayNo).status()).isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("PAY-C01 确定性业务拒绝回滚 SUBMITTING：返回 400，payStatus/payerUserId 清空且可重新提交")
    void payC01DeterministicRejectRollsBackSubmitting() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        doThrow(new DomainExceptions.ValidationException("payerUserId 非法"))
                .when(billingPort).createPayOrder(any(), any());

        MvcResult rejected = trySubmit(doctor, orderId, "bs-det-reject-" + tag, "10001");
        assertThat(rejected.getResponse().getStatus()).isEqualTo(400);
        assertThat(objectMapper.readTree(rejected.getResponse().getContentAsString()).path("code").asInt())
                .isEqualTo(ErrorCode.INVALID_PARAMETER.getCode());
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", nullValue()))
                .andExpect(jsonPath("$.data.payerUserId", nullValue()))
                .andExpect(jsonPath("$.data.version", is(0)))
                .andExpect(jsonPath("$.data.items[0].examState", is("OPENED")));

        doCallRealMethod().when(billingPort).createPayOrder(any(), any());
        MvcResult ok = trySubmit(doctor, orderId, "bs-det-reject-retry-" + tag, "10001");
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(ok.getResponse().getContentAsString()).path("data");
        assertThat(data.path("payStatus").asText()).isEqualTo("PENDING_PAYMENT");
        assertThat(data.path("version").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("PAY-C03/PAY-C04 响应全字段核验：非 SUCCESS/错单号/少退/空退款单号保留 STOPPED 返 424；错关单号恢复 NONE 返 424；远端 409 归一化 409/50005")
    void payC03AndC04InvalidResponsesKeepStoppedOrRestoreState() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String payNo = submitOrder(doctor, orderId, tag);
        markPaid(payNo);
        syncPaid(doctor, orderId, tag);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        List<BillingPort.RefundView> badRefunds = List.of(
                new BillingPort.RefundView("RF-1", payNo, new BigDecimal("45.00"), now, "FAILED"),
                new BillingPort.RefundView("RF-1", "PAY-WRONG", new BigDecimal("45.00"), now, "SUCCESS"),
                new BillingPort.RefundView("RF-1", payNo, new BigDecimal("44.00"), now, "SUCCESS"),
                new BillingPort.RefundView(" ", payNo, new BigDecimal("45.00"), now, "SUCCESS")
        );
        for (int i = 0; i < badRefunds.size(); i++) {
            doReturn(badRefunds.get(i)).when(billingPort).refundPayOrder(any(), any());
            mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                            .header("Authorization", doctor)
                            .header("Idempotency-Key", "bs-payc03-bad-" + tag + "-" + i)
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
        }

        doCallRealMethod().when(billingPort).refundPayOrder(any(), any());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "bs-payc03-good-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"患者放弃\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.payStatus", is("REFUNDED")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("REFUNDED");

        // PAY-C04 返回错 payOrderNo -> 424 且恢复 cancelState=NONE
        String tag2 = tag();
        JsonNode order2 = createSingleOrder(doctor, tag2);
        String orderId2 = order2.path("examOrderId").asText();
        String payNo2 = submitOrder(doctor, orderId2, tag2);
        doReturn(new BillingPort.ClosePayOrderView("PAY-WRONG", "CLOSED", now))
                .when(billingPort).closePayOrder(any(), any());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId2 + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "bs-payc04-bad-" + tag2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"reason\":\"未付取消\"}"))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId2)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("NONE")))
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")))
                .andExpect(jsonPath("$.data.items[0].examState", is("PENDING_PAY")));
        assertThat(billingPort.queryPayOrder(payNo2).status()).isEqualTo("PENDING_PAYMENT");

        doCallRealMethod().when(billingPort).closePayOrder(any(), any());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId2 + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "bs-payc04-good-" + tag2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"reason\":\"未付取消\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.payStatus", is("CLOSED")));
        assertThat(billingPort.queryPayOrder(payNo2).status()).isEqualTo("CLOSED");

        // joint 远端 409 映射为 50008 时，PAY-C04 业务状态拒绝归一化为 409/50005 并恢复 NONE
        String tag3 = tag();
        JsonNode order3 = createSingleOrder(doctor, tag3);
        String orderId3 = order3.path("examOrderId").asText();
        submitOrder(doctor, orderId3, tag3);
        doThrow(new DomainExceptions.IdempotencyConflictException("远端 409 已支付"))
                .when(billingPort).closePayOrder(any(), any());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId3 + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "bs-payc04-joint409-" + tag3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"reason\":\"未付取消\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId3)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("NONE")))
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")));
    }

    @Test
    @DisplayName("并发撤销 + 首次外部失败：在途 REQUESTED 门禁持续可见，失败仅恢复本次尝试且第二次撤销可串行成功")
    void concurrentCancelFailureDoesNotClobberInflightRequestedGate() throws Exception {
        String doctor = token("2001", RoleCode.ATTENDING);
        String tag = tag();
        JsonNode order = createSingleOrder(doctor, tag);
        String orderId = order.path("examOrderId").asText();
        String payNo = submitOrder(doctor, orderId, tag);

        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                firstEntered.countDown();
                release.await(10, TimeUnit.SECONDS);
                throw new DomainExceptions.StateConflictException("模拟首次关单被拒");
            }
            return invocation.callRealMethod();
        }).when(billingPort).closePayOrder(any(), any());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<MvcResult> firstFuture = null;
        Future<MvcResult> secondFuture = null;
        try {
            firstFuture = pool.submit(() -> mockMvc.perform(
                            post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                                    .header("Authorization", doctor)
                                    .header("Idempotency-Key", "bs-race-can-1-" + tag)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"version\":1,\"reason\":\"先撤销\"}"))
                    .andReturn());
            assertThat(firstEntered.await(10, TimeUnit.SECONDS)).isTrue();

            // 首次外部调用进行中：REQUESTED 独占门禁已落盘且不可被其他写操作穿透
            mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                            .header("Authorization", doctor))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.cancelState", is("REQUESTED")))
                    .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")));

            secondFuture = pool.submit(() -> mockMvc.perform(
                            post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                                    .header("Authorization", doctor)
                                    .header("Idempotency-Key", "bs-race-can-2-" + tag)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"version\":1,\"reason\":\"并发撤销\"}"))
                    .andReturn());

            release.countDown();
            MvcResult firstResult = firstFuture.get(20, TimeUnit.SECONDS);
            MvcResult secondResult = secondFuture.get(20, TimeUnit.SECONDS);
            assertThat(firstResult.getResponse().getStatus()).isEqualTo(409);
            assertThat(objectMapper.readTree(firstResult.getResponse().getContentAsString()).path("code").asInt())
                    .isEqualTo(ErrorCode.STATE_CONFLICT.getCode());
            assertThat(secondResult.getResponse().getStatus()).isEqualTo(200);
            JsonNode secondData = objectMapper.readTree(secondResult.getResponse().getContentAsString()).path("data");
            assertThat(secondData.path("cancelState").asText()).isEqualTo("CANCELLED");
            assertThat(secondData.path("payStatus").asText()).isEqualTo("CLOSED");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.payStatus", is("CLOSED")));
        assertThat(billingPort.queryPayOrder(payNo).status()).isEqualTo("CLOSED");
    }
}
