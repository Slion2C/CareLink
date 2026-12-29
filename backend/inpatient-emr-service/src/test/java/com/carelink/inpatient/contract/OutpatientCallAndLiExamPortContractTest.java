package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.JwtTokenService;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY Wave 7B-1（门诊签到叫号 N-01~05 + 李组检查防腐层 LI-CAT/LI-EXAM/LI-AI）
 * 红灯契约测试（严禁编码实现方删改断言）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OutpatientCallAndLiExamPortContractTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private LiExamPort liExamPort;

    private static LocalDate hospitalToday() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    @BeforeEach
    void resetStubQueue() {
        if (outpatientPort instanceof StubOutpatientPort stub) {
            stub.resetQueueForDate(hospitalToday());
        }
    }

    private String tokenFor(String userId, RoleCode role) {
        Set<String> wards = role == RoleCode.PATIENT || role == RoleCode.ADMIN || role == RoleCode.QC_OFFICER
                ? Set.of()
                : Set.of("W01");
        String deptId = role == RoleCode.PATIENT ? null : "1001";
        return "Bearer " + jwtTokenService.issueToken(
                new AuthenticatedActor(userId, role.name().toLowerCase(), Set.of(role), wards, deptId, "JWT"),
                Duration.ofMinutes(30)
        );
    }

    @Test
    @DisplayName("N-01~05：医生代签到 → 候诊队列按 queueNo 排序 → 叫下一位 → 重呼计数递增 → 过号跳过 → 队空返回 null")
    void outpatientCheckInAndCallQueueWorkflow() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String today = hospitalToday().toString();
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1. N-01 为当日归属 3001 的两名预约患者（60001 queueNo=1, 60002 queueNo=2）签到
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/check-in")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n01-a-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.doctorId", is("3001")))
                .andExpect(jsonPath("$.data.status", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.queueNo", is(1)))
                .andExpect(jsonPath("$.data.checkedInAt", notNullValue()));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60002/check-in")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n01-b-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CHECKED_IN")))
                .andExpect(jsonPath("$.data.queueNo", is(2)));

        // 2. N-02 查询当前医生候诊队列：无当前叫号，等待队列 2 人按 queueNo 升序
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", doc3001)
                        .param("visitDate", today))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.doctorId", is("3001")))
                .andExpect(jsonPath("$.data.currentCall", nullValue()))
                .andExpect(jsonPath("$.data.waiting", hasSize(2)))
                .andExpect(jsonPath("$.data.waiting[0].registrationId", is("60001")))
                .andExpect(jsonPath("$.data.waiting[1].registrationId", is("60002")));

        // 3. N-03 原子叫下一位 -> 叫到 60001，IN_PROGRESS，callCount=1
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n03-1-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.status", is("IN_PROGRESS")))
                .andExpect(jsonPath("$.data.calledBy", is("3001")))
                .andExpect(jsonPath("$.data.callCount", is(1)))
                .andExpect(jsonPath("$.data.calledAt", notNullValue()));

        // N-02 刷新见 currentCall=60001，waiting 仅剩 60002
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", doc3001)
                        .param("visitDate", today))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentCall.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.waiting", hasSize(1)))
                .andExpect(jsonPath("$.data.waiting[0].registrationId", is("60002")));

        // 4. N-04 指定重呼 60001 -> callCount 递增至 2
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/call")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n04-1-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.status", is("IN_PROGRESS")))
                .andExpect(jsonPath("$.data.callCount", is(2)));

        // 5. N-05 过号跳过 60001 -> status=SKIPPED
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/skip")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n05-1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"三次叫号未到诊室\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationId", is("60001")))
                .andExpect(jsonPath("$.data.status", is("SKIPPED")))
                .andExpect(jsonPath("$.data.skipReason", is("三次叫号未到诊室")));

        // 6. 再次 N-03 叫下一位 -> 叫到 60002，跳过后队空再叫返回 data=null
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n03-2-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationId", is("60002")))
                .andExpect(jsonPath("$.data.callCount", is(1)));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60002/skip")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n05-2-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"患者离开\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("SKIPPED")));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-n03-empty-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data", nullValue()));
    }

    @Test
    @DisplayName("N-01~05 安全红线：非医生角色 403、严禁跨医生抢号/代签 403、写接口幂等重放与同键异体 50008")
    void outpatientCallSecurityIsolationAndIdempotency() throws Exception {
        String doc3001 = tokenFor("2001", RoleCode.ATTENDING);
        String patient = tokenFor("10001", RoleCode.PATIENT);
        String nurse = tokenFor("2011", RoleCode.NURSE);
        String admin = tokenFor("9001", RoleCode.ADMIN);
        String tag = UUID.randomUUID().toString().substring(0, 6);

        // 1. 非医生角色（PATIENT/NURSE/ADMIN）访问叫号队列一律 403；NURSE/ADMIN 签到 403；PATIENT 缺 patientId 自助签到返回 400
        for (String forbidden : List.of(patient, nurse, admin)) {
            mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                            .header("Authorization", forbidden))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
        for (String forbidden : List.of(nurse, admin)) {
            mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/check-in")
                            .header("Authorization", forbidden)
                            .header("Idempotency-Key", "idem-forbid-" + UUID.randomUUID()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));
        }
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/check-in")
                        .header("Authorization", patient)
                        .header("Idempotency-Key", "idem-forbid-patient-" + UUID.randomUUID()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        // 2. 跨医生抢号/代签：挂号 60003 归属医生 3002，医生 3001 无权签到、叫号或跳过（403/50003）
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60003/check-in")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-cross-chk-" + tag))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60003/call")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-cross-call-" + tag))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60003/skip")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-cross-skip-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"跨医生\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code", is(ErrorCode.FORBIDDEN.getCode())));

        // 3. 缺 Idempotency-Key -> 400/50001；同键重放幂等、同键异体 -> 409/50008
        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/check-in")
                        .header("Authorization", doc3001))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(ErrorCode.INVALID_PARAMETER.getCode())));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/check-in")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-replay-chk-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CHECKED_IN")));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/check-in")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-replay-chk-" + tag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status", is("CHECKED_IN")));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/skip")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-skip-conflict-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"原因A\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipReason", is("原因A")));

        mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/skip")
                        .header("Authorization", doc3001)
                        .header("Idempotency-Key", "idem-skip-conflict-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"原因B\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code", is(ErrorCode.IDEMPOTENCY_CONFLICT.getCode())));
    }

    @Test
    @DisplayName("LiExamPort（LI-CAT-01/02、LI-EXAM-01~05、LI-AI-01）与 LiInternalFeignClient 完整契约")
    void liExamPortAndFeignClientContract() {
        // 1. LI-CAT-01 & LI-CAT-02
        LiExamPort.PortPage<LiExamPort.MedicalTechItem> checks =
                liExamPort.listMedicalTechnologies("CHECK", null, true, 1, 20);
        assertThat(checks.items()).isNotEmpty();
        assertThat(checks.items()).allSatisfy(item -> {
            assertThat(item.techType()).isEqualTo("CHECK");
            assertThat(item.enabled()).isTrue();
        });

        LiExamPort.MedicalTechItem cbc = liExamPort.getMedicalTechnology("21");
        assertThat(cbc.techType()).isEqualTo("INSPECTION");
        assertThat(cbc.techPrice()).isPositive();

        assertThatThrownBy(() -> liExamPort.getMedicalTechnology("999"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThatThrownBy(() -> liExamPort.getMedicalTechnology("40404"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);

        // 2. LI-EXAM-01：仅 payStatus=PAID 可推送；按 examRequestId 幂等接收
        var pushItem = new LiExamPort.ExamExecutionItem(
                "701", "21", "INSPECTION", "排查感染", "血常规", new BigDecimal("25.00"), BigDecimal.ONE
        );
        var unpaidPush = new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO20261221001", "60001", "10001", "3001", "PAY-UNPAID", "PENDING_PAYMENT", List.of(pushItem)
        );
        assertThatThrownBy(() -> liExamPort.pushExamExecution(unpaidPush, "li-push-unpaid"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);

        var paidPush = new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO20261221001", "60001", "10001", "3001", "PAY-PAID-1", "PAID", List.of(pushItem)
        );
        LiExamPort.ExamExecutionPushResult pushRes1 = liExamPort.pushExamExecution(paidPush, "li-push-paid-1");
        LiExamPort.ExamExecutionPushResult pushRes2 = liExamPort.pushExamExecution(paidPush, "li-push-paid-1");
        assertThat(pushRes1.examOrderId()).isEqualTo("7001");
        assertThat(pushRes1.acceptedRequestIds()).containsExactly("701");
        assertThat(pushRes2.acceptedRequestIds()).containsExactly("701");

        // 3. LI-EXAM-04：未完成必须 pending=true 且 examResult=null（不补造结果）
        LiExamPort.LiExamRequestResult pendingResult = liExamPort.getExamRequestResult("701");
        assertThat(pendingResult.pending()).isTrue();
        assertThat(pendingResult.examResult()).isNull();

        // 4. LI-EXAM-05：未执行任务可撤销且幂等
        LiExamPort.ExamExecutionCancelResult cancelRes =
                liExamPort.cancelExamExecution("7001", "患者取消检查", "li-cancel-7001");
        assertThat(cancelRes.cancelled()).isTrue();

        // 5. LI-EXAM-02 / LI-EXAM-03 / LI-AI-01
        assertThat(liExamPort.listExamReports("60001")).isNotNull();
        assertThat(liExamPort.listLisResults("60001")).isNotNull();
        LiExamPort.LiDiagnosisAdvice advice = liExamPort.getDiagnosisAdvice("7001");
        assertThat(advice.examOrderId()).isEqualTo("7001");
        assertThat(advice.status()).isIn("READY", "FAILED");

        // 6. LiInternalFeignClient 声明全部 8 个李组检查接口
        List<String> liMethods = Arrays.stream(LiInternalFeignClient.class.getDeclaredMethods())
                .map(Method::getName)
                .toList();
        assertThat(liMethods).contains(
                "listMedicalTechnologies",
                "getMedicalTechnology",
                "pushExamExecution",
                "cancelExamExecution",
                "listExamReports",
                "listLisResults",
                "getExamRequestResult",
                "getDiagnosisAdvice"
        );
    }
}
