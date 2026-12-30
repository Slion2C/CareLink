package com.carelink.inpatient.application.exam;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.application.port.OutpatientPort;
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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Wave 7B-2 application/exam 回归测试：幂等与冲突、越权边界、非法状态转换。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientExamWorkflowRegressionTest {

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

    private String tokenFor(String userId, RoleCode role) {
        return tokenFor(userId, role, Set.of());
    }

    private String tokenFor(String userId, RoleCode role, Set<String> scopes) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String deptId;
        if (role == RoleCode.PATIENT) {
            deptId = null;
        } else if ("2002".equals(userId)) {
            deptId = "1002";
        } else {
            deptId = "1001";
        }
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT", scopes),
                Duration.ofMinutes(30)
        );
    }

    private JsonNode createSingleOrder(String doctorToken, String registrationId, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/" + registrationId + "/exam-orders")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "reg-create-" + tag)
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

    private String submitOrder(String doctorToken, String orderId, int version, String tag) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "reg-submit-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + ",\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("payOrderNo").asText();
    }

    private void syncPaid(String doctorToken, String orderId, String tag) throws Exception {
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctorToken)
                        .header("Idempotency-Key", "reg-sync-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
    }

    @Test
    @DisplayName("幂等与冲突：创建/提交/同步/签到/回写同键重放，同键异体 50008，回写新键重复提交 409")
    void idempotencyReplayAndConflictsAcrossWorkflow() throws Exception {
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String patientSelf = tokenFor("10001", RoleCode.PATIENT);
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = tag();

        String createBody = """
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
                """;
        MvcResult firstCreate = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-cr-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode created = objectMapper.readTree(firstCreate.getResponse().getContentAsString()).path("data");
        String orderId = created.path("examOrderId").asText();
        String reqId = created.path("items").get(0).path("examRequestId").asText();
        String orderNo = created.path("examOrderNo").asText();
        createdOrderIds.add(Long.parseLong(orderId));

        // 创建同键同体重放返回同一单
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-cr-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.examOrderId", is(orderId)));
        Integer orderNoCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM exam_order WHERE exam_order_no = ?", Integer.class, orderNo);
        assertThat(orderNoCount).isEqualTo(1);

        // 创建同键异体 50008
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-cr-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "改内容",
                                  "items": [
                                    {
                                      "medicalTechnologyId": "36",
                                      "examType": "CHECK",
                                      "requestInfo": "常规心电图",
                                      "quantity": 2
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // 提交同键同体重放，版本不重复推进
        MvcResult firstSubmit = mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version", is(1)))
                .andReturn();
        String payNo = objectMapper.readTree(firstSubmit.getResponse().getContentAsString())
                .path("data").path("payOrderNo").asText();
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payOrderNo", is(payNo)))
                .andExpect(jsonPath("$.data.version", is(1)));
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sub-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":99,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));

        // 已提交后使用新幂等键 + 过期 version -> 50007
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sub-stale-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.VERSION_CONFLICT.getCode())));

        // 同步缴费同键同体重放，换新键重试仍幂等推送 LI-EXAM-01
        ((StubBillingPort) billingPort).markPaid(payNo);
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sync-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.items[0].examState", is("PAID")));
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sync-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "idem-sync-retry-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));
        assertThat(liExamPort.getExamRequestResult(reqId).pending()).isTrue();

        // 签到同键重放，新键重复签到 50005
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", patientSelf)
                        .header("Idempotency-Key", "idem-chk-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")));
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", patientSelf)
                        .header("Idempotency-Key", "idem-chk-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")));
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", patientSelf)
                        .header("Idempotency-Key", "idem-chk-dup-" + tag))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 执行回写同键重放，同键异体 50008
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-a-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\",\"equipmentId\":\"15\",\"assignReason\":\"1号机\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("ASSIGNED")));
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-a-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\",\"equipmentId\":\"15\",\"assignReason\":\"1号机\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("ASSIGNED")));
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-a-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"EXECUTING\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "idem-exec-d-" + tag)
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
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("READY")))
                .andExpect(jsonPath("$.data.items[0].examResult", is("心电图大致正常")));
    }

    @Test
    @DisplayName("越权边界：开单/提交/同步/查询/签到/内部接口/回写/撤销的角色、科室、本人与 scope 校验")
    void authorizationBoundariesAcrossEndpoints() throws Exception {
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String doctorSameDept = tokenFor("2003", RoleCode.ATTENDING);
        String doctorCrossDept = tokenFor("2002", RoleCode.RESIDENT);
        String noDoctorProfile = tokenFor("9999", RoleCode.RESIDENT);
        String patientSelf = tokenFor("10001", RoleCode.PATIENT);
        String patientOther = tokenFor("10002", RoleCode.PATIENT);
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String qc = tokenFor("9002", RoleCode.QC_OFFICER);
        String nurse = tokenFor("2011", RoleCode.NURSE);
        String liRead = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:read"));
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String emrRead = tokenFor("8802", RoleCode.ADMIN, Set.of("inpatient.emr:read"));
        String patientReadScope = tokenFor("10001", RoleCode.PATIENT, Set.of("shen.exam:read"));
        String patientWriteScope = tokenFor("10001", RoleCode.PATIENT, Set.of("shen.exam:write"));
        String tag = tag();

        // SH-EXAM-01 角色与归属越权
        String validCreateBody = """
                {
                  "clinicalDiagnosis": "测试",
                  "items": [{"medicalTechnologyId":"36","examType":"CHECK","requestInfo":"心电图","quantity":1}]
                }
                """;
        for (String forbiddenToken : List.of(nurse, patientSelf, admin, noDoctorProfile)) {
            mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                            .header("Authorization", forbiddenToken)
                            .header("Idempotency-Key", "sec-create-forbid-" + tag + "-" + Math.abs(forbiddenToken.hashCode()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(validCreateBody))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60003/exam-orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "sec-create-cross-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreateBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/50099/exam-orders")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "sec-create-cancelled-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreateBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        JsonNode order = createSingleOrder(doctor, "60001", tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();

        // SH-EXAM-02 仅原开单医生
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", doctorSameDept)
                        .header("Idempotency-Key", "sec-sub-other-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/submit")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "sec-sub-admin-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isForbidden());
        String payNo = submitOrder(doctor, orderId, 0, tag);

        // SH-EXAM-03 严禁 ADMIN/PATIENT，同科室医生允许；未付时不得伪造 PAID
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "sec-sync-admin-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", patientSelf)
                        .header("Idempotency-Key", "sec-sync-patient-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctorCrossDept)
                        .header("Idempotency-Key", "sec-sync-cross-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctorSameDept)
                        .header("Idempotency-Key", "sec-sync-samedept-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PENDING_PAYMENT")));

        // SH-EXAM-04 患者本人/本人以外、ADMIN、QC、同科室与跨科室医生
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", patientOther))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", admin))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctorCrossDept))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", qc))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctorSameDept))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", patientSelf))
                .andExpect(status().isOk());

        // 支付并同步后校验签到与内部接口鉴权
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);

        // 同科室非开单医生对已 PAID 订单可再次同步并幂等推送，跨科室医生仍 403
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctorSameDept)
                        .header("Idempotency-Key", "sec-sync-samedept-paid-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.items[0].examState", is("PAID")));
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/sync-payment")
                        .header("Authorization", doctorCrossDept)
                        .header("Idempotency-Key", "sec-sync-cross-paid-" + tag))
                .andExpect(status().isForbidden());
        assertThat(liExamPort.getExamRequestResult(reqId).pending()).isTrue();

        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", patientOther)
                        .header("Idempotency-Key", "sec-chk-other-" + tag))
                .andExpect(status().isForbidden());
        // QC_OFFICER 仅可只读查询，不具签到写权限
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", qc)
                        .header("Idempotency-Key", "sec-chk-qc-" + tag))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "sec-chk-admin-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", doctorCrossDept)
                        .header("Idempotency-Key", "sec-chk-cross-" + tag))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", nurse)
                        .header("Idempotency-Key", "sec-chk-nurse-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")));
        Long operatorDoctorId = jdbcTemplate.queryForObject(
                "SELECT operator_doctor_id FROM exam_check_in WHERE exam_request_id = ?",
                Long.class, Long.parseLong(reqId));
        assertThat(operatorDoctorId).isNull();

        mockMvc.perform(get("/internal/shen/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", patientReadScope))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/internal/shen/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", admin))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/internal/shen/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", emrRead))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")));
        mockMvc.perform(get("/internal/shen/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", liRead))
                .andExpect(status().isOk());

        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", patientWriteScope)
                        .header("Idempotency-Key", "sec-exec-patient-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", emrRead)
                        .header("Idempotency-Key", "sec-exec-read-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "sec-exec-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("ASSIGNED")));

        // SH-EXAM-06 仅原开单医生（即使分项已执行也先鉴权 403）
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctorSameDept)
                        .header("Idempotency-Key", "sec-can-other-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"越权\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", admin)
                        .header("Idempotency-Key", "sec-can-admin-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"越权\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("非法状态转换与不可变：未签到回写/倒退/重复 DONE/已执行撤销/过期版本全部 409，成功不改申请与缴费主数据")
    void illegalStateTransitionsAndImmutableFields() throws Exception {
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = tag();

        JsonNode order = createSingleOrder(doctor, "60001", tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, 0, tag);

        // 未支付/未签到直接回写执行 -> 409
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-prechk-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);

        // 已付未签到直接回写执行 -> 409
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-nocheckin-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 医生代签，operatorDoctorId 记录医生 ID
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "ill-chk-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")));
        Long operatorDoctorId = jdbcTemplate.queryForObject(
                "SELECT operator_doctor_id FROM exam_check_in WHERE exam_request_id = ?",
                Long.class, Long.parseLong(reqId));
        assertThat(operatorDoctorId).isEqualTo(3001L);

        // 非法目标枚举 -> 400
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-badstate-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"PAID\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // CHECKED_IN -> ASSIGNED 合法；ASSIGNED 重复 -> 409；ASSIGNED 状态禁止撤销 -> 409
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-assign-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\",\"equipmentId\":\"15\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("ASSIGNED")));
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-assign-again-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"ASSIGNED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "ill-can-assigned-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":2,\"reason\":\"执行中\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // ASSIGNED -> DONE 合法；DONE 后倒退/重复写入 -> 409，结果不被覆盖
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-done-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "examState": "DONE",
                                  "examResult": "首次结果",
                                  "resultFileId": "9004",
                                  "finishTime": "2026-12-21T16:10:00+08:00",
                                  "executorDoctorId": "33"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("DONE")));
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-regress-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"EXECUTING\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));
        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ill-exec-done-again-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examState\":\"DONE\",\"examResult\":\"篡改结果\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 全部 DONE 后撤销 -> 409
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + orderId + "/cancel")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "ill-can-done-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":3,\"reason\":\"已完成\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.STATE_CONFLICT.getCode())));

        // 主数据与缴费字段未被回写命令篡改
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")))
                .andExpect(jsonPath("$.data.payOrderNo", is(payNo)))
                .andExpect(jsonPath("$.data.totalAmount", is(45.00)))
                .andExpect(jsonPath("$.data.items[0].itemName", is("心电图")))
                .andExpect(jsonPath("$.data.items[0].itemPrice", is(45.00)))
                .andExpect(jsonPath("$.data.items[0].examType", is("CHECK")))
                .andExpect(jsonPath("$.data.items[0].examResult", is("首次结果")))
                .andExpect(jsonPath("$.data.items[0].resultFileId", is("9004")))
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("READY")));
    }

    @Test
    @DisplayName("LI-AI-01 抛出运行时异常时 SH-EXAM-05 仍返回 200，allDone=true 且 adviceStatus 降级 FAILED")
    void liAiRuntimeExceptionDegradesFailedWithoutBlockingExecution() throws Exception {
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = tag();

        JsonNode order = createSingleOrder(doctor, "60001", tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, 0, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "ai-throws-chk-" + tag))
                .andExpect(status().isOk());
        ((StubLiExamPort) liExamPort).markDiagnosisAdviceThrows(orderId);

        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ai-throws-done-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "examState": "DONE",
                                  "examResult": "心电图大致正常",
                                  "resultFileId": "9005",
                                  "finishTime": "2026-12-21T16:20:00+08:00",
                                  "executorDoctorId": "33"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.examState", is("DONE")));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("FAILED")));

        // 李组后续恢复 READY 后，医生通过详情或挂号列表读取应自动同步 adviceStatus=READY 并落库
        ((StubLiExamPort) liExamPort).clearDiagnosisAdviceOverride(orderId);

        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].examOrderId", is(orderId)))
                .andExpect(jsonPath("$.data[0].allDone", is(true)))
                .andExpect(jsonPath("$.data[0].adviceStatus", is("READY")))
                .andExpect(jsonPath("$.data[0].diagnosisAdvice", org.hamcrest.Matchers.notNullValue()));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("READY")))
                .andExpect(jsonPath("$.data.diagnosisAdvice", org.hamcrest.Matchers.notNullValue()));
    }

    @Test
    @DisplayName("详情接口读时自愈：LI-AI-01 从 FAILED 恢复 READY 后 GET /exam-orders/{id} 自动同步落库")
    void getExamOrderRefreshesAdviceStatusToReadyWhenRecovered() throws Exception {
        String doctor = tokenFor("2001", RoleCode.ATTENDING);
        String liWrite = tokenFor("8801", RoleCode.ADMIN, Set.of("shen.exam:write"));
        String tag = tag();

        JsonNode order = createSingleOrder(doctor, "60001", tag);
        String orderId = order.path("examOrderId").asText();
        String reqId = order.path("items").get(0).path("examRequestId").asText();
        String payNo = submitOrder(doctor, orderId, 0, tag);
        ((StubBillingPort) billingPort).markPaid(payNo);
        syncPaid(doctor, orderId, tag);
        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + reqId + "/check-in")
                        .header("Authorization", doctor)
                        .header("Idempotency-Key", "ai-heal-chk-" + tag))
                .andExpect(status().isOk());
        ((StubLiExamPort) liExamPort).markDiagnosisAdviceFailed(orderId);

        mockMvc.perform(post("/internal/shen/v1/exam-requests/" + reqId + "/execution")
                        .header("Authorization", liWrite)
                        .header("Idempotency-Key", "ai-heal-done-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "examState": "DONE",
                                  "examResult": "血常规白细胞轻度升高",
                                  "resultFileId": "9006",
                                  "finishTime": "2026-12-30T17:53:00+08:00",
                                  "executorDoctorId": "33"
                                }
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.adviceStatus", is("FAILED")));

        ((StubLiExamPort) liExamPort).clearDiagnosisAdviceOverride(orderId);

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.adviceStatus", is("READY")));

        // 已经 READY 后即使下游再次故障也不应被降级回 FAILED
        ((StubLiExamPort) liExamPort).markDiagnosisAdviceThrows(orderId);
        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + orderId)
                        .header("Authorization", doctor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.adviceStatus", is("READY")));
    }
}
