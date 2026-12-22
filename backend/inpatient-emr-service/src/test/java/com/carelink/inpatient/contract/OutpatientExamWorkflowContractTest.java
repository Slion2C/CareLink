package com.carelink.inpatient.contract;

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
 * AGY Wave 7B-2（门诊检查检验全闭环 S1~S3 + SH-EXAM-01~06 + SH-CHK-01~02）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientExamWorkflowContractTest {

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

    @Test
    @DisplayName("SH-EXAM-01~05 + SH-CHK-01~02 全闭环：权威定价 → PAY-C01 → 实付核验推 LI-EXAM-01 → 分项签到 → 回写结果与 allDone/LI-AI-01")
    void fullOutpatientExamWorkflowEndToEnd() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String patientSelf = tokenFor("10001", RoleCode.PATIENT);
        String patientOther = tokenFor("10002", RoleCode.PATIENT);
        String liRead = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:read"));
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String liNoScope = tokenFor("8801", RoleCode.ADMIN, Set.of());
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1. SH-EXAM-01 创建含血常规(21, INSPECTION, 25.00)与胸部CT(35, CHECK, 260.00)的检查申请
        MvcResult createRes = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-ex-create-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "急性支气管炎待排",
                                  "items": [
                                    {
                                      "medicalTechnologyId": "21",
                                      "examType": "INSPECTION",
                                      "requestInfo": "排查感染",
                                      "quantity": 1
                                    },
                                    {
                                      "medicalTechnologyId": "35",
                                      "examType": "CHECK",
                                      "requestInfo": "排查肺部感染",
                                      "quantity": 1
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.patientId", is("10001")))
                .andExpect(jsonPath("$.data.doctorId", is("3001")))
                .andExpect(jsonPath("$.data.totalAmount", is(285.00)))
                .andExpect(jsonPath("$.data.allDone", is(false)))
                .andExpect(jsonPath("$.data.adviceStatus", is("NONE")))
                .andExpect(jsonPath("$.data.cancelState", is("NONE")))
                .andExpect(jsonPath("$.data.version", is(0)))
                .andExpect(jsonPath("$.data.items", hasSize(2)))
                .andExpect(jsonPath("$.data.items[0].examState", is("OPENED")))
                .andExpect(jsonPath("$.data.items[0].checkInStatus", is("NOT_CHECKED_IN")))
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data");
        String examOrderId = created.path("examOrderId").asText();
        String req1 = created.path("items").get(0).path("examRequestId").asText();
        String req2 = created.path("items").get(1).path("examRequestId").asText();
        createdOrderIds.add(Long.parseLong(examOrderId));

        // 2. SH-EXAM-02 提交并调余组 PAY-C01 创建检查缴费单
        MvcResult submitRes = mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + examOrderId + "/submit")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-ex-submit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payOrderNo", notNullValue()))
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")))
                .andExpect(jsonPath("$.data.version", is(1)))
                .andExpect(jsonPath("$.data.items[0].examState", is("PENDING_PAY")))
                .andExpect(jsonPath("$.data.items[1].examState", is("PENDING_PAY")))
                .andReturn();
        String payOrderNo = objectMapper.readTree(submitRes.getResponse().getContentAsString())
                .path("data").path("payOrderNo").asText();

        // 3. 未支付时：SH-CHK-01 严禁签到（409/50005），SH-CHK-02 返回 NOT_CHECKED_IN + PENDING_PAYMENT
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + req1 + "/check-in")
                        .header("Authorization", patientSelf)
                        .header("Idempotency-Key", "idem-chk-unpaid-" + tag))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        mockMvc.perform(get("/internal/shen/v1/exam-requests/" + req1 + "/check-in")
                        .header("Authorization", liRead))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examRequestId", is(req1)))
                .andExpect(jsonPath("$.data.checkInStatus", is("NOT_CHECKED_IN")))
                .andExpect(jsonPath("$.data.checkedInAt", nullValue()))
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")))
                .andExpect(jsonPath("$.data.examState", is("PENDING_PAY")));

        // 未支付时 SH-EXAM-03 不得伪造已支付
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + examOrderId + "/sync-payment")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-sync-unpaid-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")))
                .andExpect(jsonPath("$.data.items[0].examState", is("PENDING_PAY")));

        // 4. 模拟患者完成缴费 -> SH-EXAM-03 核验 PAY-C02 后写 PAID 并推送 LI-EXAM-01
        ((StubBillingPort) billingPort).markPaid(payOrderNo);
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + examOrderId + "/sync-payment")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-sync-paid-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.items[0].examState", is("PAID")))
                .andExpect(jsonPath("$.data.items[1].examState", is("PAID")));

        assertThat(liExamPort.getExamRequestResult(req1).pending()).isTrue();
        assertThat(liExamPort.getExamRequestResult(req2).pending()).isTrue();

        // 5. SH-CHK-01 分项签到：患者本人经 COM-18 签到分项 1，医生代签分项 2；非本人 PATIENT 越权 403
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + req1 + "/check-in")
                        .header("Authorization", patientOther)
                        .header("Idempotency-Key", "idem-chk-other-" + tag))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + req1 + "/check-in")
                        .header("Authorization", patientSelf)
                        .header("Idempotency-Key", "idem-chk-1-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.examState", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.checkedInAt", notNullValue()));

        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + req2 + "/check-in")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-chk-2-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.examState", is("CHECKED_IN")));

        // SH-CHK-02 缺 scope 403；合法返回 CHECKED_IN + PAID
        mockMvc.perform(get("/internal/shen/v1/exam-requests/" + req1 + "/check-in")
                        .header("Authorization", liNoScope))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(get("/internal/shen/v1/exam-requests/" + req1 + "/check-in")
                        .header("Authorization", liRead))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.examState", is("CHECKED_IN")));

        // 6. SH-EXAM-05 李组回写执行与结果（缺 scope 403；逐项推进，全 DONE 自动置 allDone=true 与 adviceStatus=READY）
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + req1 + "/execution")
                        .header("Authorization", liRead)
                        .header("Idempotency-Key", "idem-exec-noscope-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\",\"equipmentId\":\"12\",\"assignReason\":\"最短队列\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + req1 + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-1a-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\",\"equipmentId\":\"12\",\"assignReason\":\"检验最短队列\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("ASSIGNED")));

        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + req1 + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-1d-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "examState": "DONE",
                                  "examResult": "白细胞 11.2 x 10^9/L 偏高",
                                  "resultFileId": "9001",
                                  "finishTime": "2026-12-21T15:20:00+08:00",
                                  "executorDoctorId": "31"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("DONE")));

        // 仅 1/2 完成时 allDone=false
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + examOrderId)
                        .header("Authorization", doc3001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(false)))
                .andExpect(jsonPath("$.data.adviceStatus", is("NONE")));

        // 第二项 DONE -> allDone=true, adviceStatus=READY
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + req2 + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-2d-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "examState": "DONE",
                                  "equipmentId": "15",
                                  "assignReason": "CT 1号机",
                                  "examResult": "双肺纹理增粗，未见明显实变影",
                                  "resultFileId": "9002",
                                  "finishTime": "2026-12-21T15:35:00+08:00",
                                  "executorDoctorId": "32"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("DONE")));

        // 7. SH-EXAM-04 患者本人与开单医生均可读；他人 PATIENT 403；校验主数据与缴费未被篡改
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + examOrderId)
                        .header("Authorization", patientSelf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalAmount", is(285.00)))
                .andExpect(jsonPath("$.data.payOrderNo", is(payOrderNo)))
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("READY")))
                .andExpect(jsonPath("$.data.items[0].examResult", is("白细胞 11.2 x 10^9/L 偏高")))
                .andExpect(jsonPath("$.data.items[1].resultFileId", is("9002")));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + examOrderId)
                        .header("Authorization", patientOther))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
    }

    @Test
    @DisplayName("SH-EXAM-06 撤销门禁：OPENED 直撤、PENDING_PAY 走 PAY-C04 关单、PAID 走 LI-EXAM-05→PAY-C03 退费、已执行/拒停禁止退款")
    void examOrderCancelLifecycleAndSafetyGates() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 路径 A：OPENED 未建缴费单直接撤销
        JsonNode orderA = createSingleCheckOrder(doc3001, "60001", "a-" + tag);
        String idA = orderA.path("examOrderId").asText();
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + idA + "/cancel")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-can-a-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"reason\":\"改选方案\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.items[0].examState", is("CANCELLED")));

        // 路径 B：PENDING_PAY 未付单 -> 调 PAY-C04 关闭缴费单
        JsonNode orderB = createSingleCheckOrder(doc3001, "60001", "b-" + tag);
        String idB = orderB.path("examOrderId").asText();
        String payB = submitOrder(doc3001, idB, 0, "10001", "b-" + tag);
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + idB + "/cancel")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-can-b-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"reason\":\"未付取消\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("CLOSED")))
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.items[0].examState", is("CANCELLED")));
        assertThat(billingPort.queryPayOrder(payB).status()).isEqualTo("CLOSED");

        // 路径 C：PAID 未执行 -> 先 LI-EXAM-05 停执行再 PAY-C03 全额退款
        JsonNode orderC = createSingleCheckOrder(doc3001, "60001", "c-" + tag);
        String idC = orderC.path("examOrderId").asText();
        String reqC = orderC.path("items").get(0).path("examRequestId").asText();
        String payC = submitOrder(doc3001, idC, 0, "10001", "c-" + tag);
        ((StubBillingPort) billingPort).markPaid(payC);
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + idC + "/sync-payment")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-sync-c-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + idC + "/cancel")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-can-c-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"患者放弃检查\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("REFUNDED")))
                .andExpect(jsonPath("$.data.cancelState", is("CANCELLED")))
                .andExpect(jsonPath("$.data.items[0].examState", is("CANCELLED")));
        assertThat(billingPort.queryPayOrder(payC).status()).isEqualTo("REFUNDED");

        // 已撤销单禁止再回写执行或签到
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqC + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-after-can-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\",\"equipmentId\":\"12\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 路径 D：李组拒绝停止执行（已进入执行）-> 409/50005 且绝不退款
        JsonNode orderD = createSingleCheckOrder(doc3001, "60001", "d-" + tag);
        String idD = orderD.path("examOrderId").asText();
        String payD = submitOrder(doc3001, idD, 0, "10001", "d-" + tag);
        ((StubBillingPort) billingPort).markPaid(payD);
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + idD + "/sync-payment")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-sync-d-" + tag))
                .andExpect(status().isOk());
        ((StubLiExamPort) liExamPort).markCancelRejected(idD);

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + idD + "/cancel")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-can-d-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"执行中尝试取消\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        assertThat(billingPort.queryPayOrder(payD).status()).isEqualTo("PAID");
    }

    @Test
    @DisplayName("检查开单安全与降级：跨医生 403、字典 999 返 424、类型错配/停用 400、过期 version 50007、LI-AI-01 降级 FAILED 不阻断回写")
    void examSecurityValidationAndAiDegradation() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1. 跨医生开单（60003 归属 3002）-> 403/50003
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60003/exam-orders")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-cross-ex-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "测试",
                                  "items": [{"medicalTechnologyId":"21","examType":"INSPECTION","requestInfo":"查血","quantity":1}]
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 2. 字典不可用（999）-> 424/50010；停用项（99）或类型错配（21 标成 CHECK）-> 400/50001
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-999-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "测试",
                                  "items": [{"medicalTechnologyId":"999","examType":"CHECK","requestInfo":"故障","quantity":1}]
                                }
                                """))
                .andExpect(status().isFailedDependency())
                .andExpect(jsonPath("$.code", is(ErrorCode.EXTERNAL_DEPENDENCY_UNAVAILABLE.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-mismatch-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "测试",
                                  "items": [{"medicalTechnologyId":"21","examType":"CHECK","requestInfo":"类型不符","quantity":1}]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-disabled-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "测试",
                                  "items": [{"medicalTechnologyId":"99","examType":"CHECK","requestInfo":"停用项目","quantity":1}]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 3. 过期 version 提交 -> 409/50007
        JsonNode order = createSingleCheckOrder(doc3001, "60001", "deg-" + tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();

        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-stale-ver-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":99,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // 4. LI-AI-01 降级 FAILED 不阻断 SH-EXAM-05 结果回写，allDone=true 且 adviceStatus=FAILED
        String payNo = submitOrder(doc3001, orderId, 0, "10001", "deg-" + tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-sync-deg-" + tag))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-chk-deg-" + tag))
                .andExpect(status().isOk());
        ((StubLiExamPort) liExamPort).markDiagnosisAdviceFailed(orderId);

        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-done-deg-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "examState": "DONE",
                                  "examResult": "心电图大致正常",
                                  "resultFileId": "9003",
                                  "finishTime": "2026-12-21T16:00:00+08:00",
                                  "executorDoctorId": "33"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("DONE")));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doc3001))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("FAILED")));
    }

    private JsonNode createSingleCheckOrder(String doctorToken, String registrationId, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/" + registrationId + "/exam-orders")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-single-ex-" + tag)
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

    private String submitOrder(String doctorToken, String orderId, int version, String payerUserId, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "idem-sub-ex-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + ",\"payerUserId\":\"" + payerUserId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("payOrderNo").asText();
    }
}
