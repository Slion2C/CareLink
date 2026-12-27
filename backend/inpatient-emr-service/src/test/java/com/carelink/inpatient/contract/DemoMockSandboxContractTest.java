package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGY 测试阶段本地 Mock 演示数据与虚拟联调接口红灯契约测试（严禁编码实现方删改断言）：
 * 仅在 demo-auth-enabled=true + seed.enabled=true + integration.mode=local-stub 下装配，
 * 不计入 151 个正式业务端点，生产与 joint 环境零暴露。
 */
@SpringBootTest(properties = {
        "carelink.security.demo-auth-enabled=true",
        "carelink.seed.enabled=true",
        "carelink.integration.mode=local-stub",
        // mock 端点现须 ADMIN 或内部密钥头：契约测试以内部密钥头调用，
        // complete 仍带医生 token 验证归属（密钥头只过安全层，不替代医生身份）。
        "carelink.integration.internal-service-secret=demo-mock-contract-secret-0123456789"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class DemoMockSandboxContractTest {

    private static final String MOCK_SECRET = "demo-mock-contract-secret-0123456789";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    private String loginOutpatient(String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/inpatient/v1/demo-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + role + "\",\"workstation\":\"OUTPATIENT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("本地演示启动即有门诊模板、已签到候诊队列、三类过敏档案与可模拟患者到院签到")
    void localDemoShouldProvideTemplatesQueueAllergiesAndSimulateArrival() throws Exception {
        String attendingOp = loginOutpatient("ATTENDING");
        String chiefOp = loginOutpatient("CHIEF");

        // 1. 门诊病历模板已由 DemoSeedRunner 预置
        MvcResult tplRes = mockMvc.perform(get("/api/inpatient/v1/config/emr-templates")
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andReturn();
        String tplBody = tplRes.getResponse().getContentAsString();
        assertThat(tplBody).contains("OUTPATIENT_INITIAL");
        assertThat(tplBody).contains("OUTPATIENT_FOLLOWUP");

        // 2. 场景总览接口返回今日队列与常用检查/药品速查
        mockMvc.perform(get("/api/inpatient/v1/demo-auth/mock/scenarios")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.outpatientQueue.length()", greaterThanOrEqualTo(5)))
                .andExpect(jsonPath("$.data.quickExams.length()", greaterThanOrEqualTo(3)))
                .andExpect(jsonPath("$.data.quickDrugs.length()", greaterThanOrEqualTo(3)));

        // 3. 候诊队列与当前时段自洽：开诊时段（08:00–17:30）已签到候诊；
        //    晚间今日上午已就诊、清晨/深夜今日预约未签到，均无候诊堆积
        int expectedWaiting = clinicOpen() ? 3 : 0;
        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.waiting.length()",
                        clinicOpen() ? greaterThanOrEqualTo(expectedWaiting) : is(0)));

        mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", chiefOp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.waiting.length()",
                        clinicOpen() ? greaterThanOrEqualTo(1) : is(0)));

        // 4. 模拟余组患者到院新挂号并自动签到
        MvcResult arrivalRes = mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/outpatient-visits/simulate-arrival")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"doctorId\":\"3001\",\"patientId\":\"10001\",\"autoCheckIn\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.registrationId", notNullValue()))
                .andExpect(jsonPath("$.data.status", is("CHECKED_IN")))
                .andReturn();
        String newRegId = objectMapper.readTree(arrivalRes.getResponse().getContentAsString())
                .path("data").path("registrationId").asText();

        MvcResult queueAfter = mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(queueAfter.getResponse().getContentAsString()).contains(newRegId);

        // 5. 预置本地三类过敏档案（10001 NONE_KNOWN / 10002 UNKNOWN / 10005 HAS_ALLERGY）
        mockMvc.perform(get("/api/inpatient/v1/patients/10001/allergies")
                        .param("purpose", "OUTPATIENT").param("registrationId", "60001")
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allergyStatus", is("NONE_KNOWN")));

        mockMvc.perform(get("/api/inpatient/v1/patients/10002/allergies")
                        .param("purpose", "OUTPATIENT").param("registrationId", "60002")
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allergyStatus", is("UNKNOWN")));

        mockMvc.perform(get("/api/inpatient/v1/patients/10005/allergies")
                        .param("purpose", "OUTPATIENT").param("registrationId", "60004")
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allergyStatus", is("HAS_ALLERGY")));
    }

    @Test
    @DisplayName("虚拟联调接口完整打通：检查建单→提交缴费→模拟支付→同步PAID→分项签到→模拟李组回写DONE；处方→签到→模拟缺药退回")
    void mockSandboxShouldDriveFullExamAndPrescriptionWorkflows() throws Exception {
        String attendingOp = loginOutpatient("ATTENDING");

        // 1. 新建检查单
        MvcResult createExam = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/exam-orders")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-mock-exam-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "clinicalDiagnosis": "急性支气管炎",
                                  "items": [
                                    {"medicalTechnologyId": "21", "examType": "INSPECTION", "requestInfo": "血常规", "quantity": 1}
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode examData = objectMapper.readTree(createExam.getResponse().getContentAsString()).path("data");
        String examOrderId = examData.path("examOrderId").asText();
        String examRequestId = examData.path("items").get(0).path("examRequestId").asText();

        // 2. 提交余组缴费单
        MvcResult submitPay = mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + examOrderId + "/submit")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-mock-exam-submit-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"payerUserId\":\"10001\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String payOrderNo = objectMapper.readTree(submitPay.getResponse().getContentAsString())
                .path("data").path("payOrderNo").asText();
        assertThat(payOrderNo).isNotBlank();

        // 3. 虚拟模拟余组患者支付
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/pay-orders/" + payOrderNo + "/pay")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.status", is("PAID")));

        // 4. 医生同步缴费变 PAID 并分项签到
        mockMvc.perform(post("/api/inpatient/v1/exam-orders/" + examOrderId + "/sync-payment")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-mock-exam-sync-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus", is("PAID")));

        mockMvc.perform(post("/api/inpatient/v1/exam-requests/" + examRequestId + "/check-in")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-mock-exam-chk-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkInStatus", is("CHECKED_IN")));

        // 5. 虚拟模拟李组完成检查并回调 SH-EXAM-05
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/exam-requests/" + examRequestId + "/complete")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"examResult\":\"白细胞计数 11.2×10^9/L，轻度升高\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.examState", is("DONE")));

        mockMvc.perform(get("/api/inpatient/v1/exam-orders/" + examOrderId)
                        .header("Authorization", attendingOp))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allDone", is(true)))
                .andExpect(jsonPath("$.data.items[0].examState", is("DONE")));

        // 6. 开处方 + 药房签到 + 虚拟模拟李组药房缺药退回 SH-RX-07
        MvcResult createRx = mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/60001/prescriptions")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-mock-rx-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "diagnosis": "急性支气管炎",
                                  "examOrderId": "%s",
                                  "items": [
                                    {"drugId": "5", "drugUsage": "每次1粒，每日3次", "drugNumber": 2}
                                  ]
                                }
                                """.formatted(examOrderId)))
                .andExpect(status().isCreated())
                .andReturn();
        String prescriptionNo = objectMapper.readTree(createRx.getResponse().getContentAsString())
                .path("data").path("prescriptionNo").asText();

        mockMvc.perform(post("/api/inpatient/v1/prescriptions/" + prescriptionNo + "/check-in")
                        .header("Authorization", attendingOp)
                        .header("Idempotency-Key", "idem-mock-rx-chk-1"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/prescriptions/" + prescriptionNo + "/pharmacy-event")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pharmacyStatus\":\"RETURNED\",\"returnReason\":\"演示模拟缺药退回\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)))
                .andExpect(jsonPath("$.data.pharmacyStatus", is("RETURNED")));

        // 7. 重置演示队列接口可用
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(200)));
    }

    @Test
    @DisplayName("本地虚拟完成接诊接口释放当前诊位后可顺畅呼叫下一位，且支持幂等与非法状态拦截")
    void mockSandboxShouldCompleteInProgressVisitAndReleaseCallSlot() throws Exception {
        String attendingOp = loginOutpatient("ATTENDING");
        String chiefOp = loginOutpatient("CHIEF");

        // 重置当日演示队列：开诊时段 60001/60002 处于 CHECKED_IN；
        // 非开诊时段队列自洽为空候诊（晚间已就诊/清晨预约未签到），叫号无候诊可呼
        mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                .andExpect(status().isOk());

        if (!clinicOpen()) {
            mockMvc.perform(get("/api/inpatient/v1/outpatient-visits/call-queue")
                            .header("Authorization", attendingOp))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.waiting.length()", is(0)));
            return;
        }

        try {
            // 1. 呼叫下一位 -> 60001 进入 IN_PROGRESS 占诊位
            mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                            .header("Authorization", attendingOp)
                            .header("Idempotency-Key", "idem-mock-complete-call-1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.registrationId", is("60001")))
                    .andExpect(jsonPath("$.data.status", is("IN_PROGRESS")));

            // 2. 未完成前再次 call-next 必须被 409 拦截
            mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                            .header("Authorization", attendingOp)
                            .header("Idempotency-Key", "idem-mock-complete-call-blocked"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code", is(50005)));

            // 3. 尚未叫号的 CHECKED_IN 挂号 60002 不允许直接完成接诊 -> 409
            mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/outpatient-visits/60002/complete")
                            .header("Authorization", attendingOp)
                            .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code", is(50005)));

            // 4. 非本人医生（3004 主任医师）尝试结束 60001 -> 403
            mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/outpatient-visits/60001/complete")
                            .header("Authorization", chiefOp)
                            .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code", is(50003)));

            // 5. 本人主治医师完成 60001 接诊 -> VISITED，且重复调用幂等
            mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/outpatient-visits/60001/complete")
                            .header("Authorization", attendingOp)
                            .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code", is(200)))
                    .andExpect(jsonPath("$.data.registrationId", is("60001")))
                    .andExpect(jsonPath("$.data.status", is("VISITED")));

            mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/outpatient-visits/60001/complete")
                            .header("Authorization", attendingOp)
                            .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status", is("VISITED")));

            // 6. 释放诊位后，再次 call-next 顺畅叫出 60002
            mockMvc.perform(post("/api/inpatient/v1/outpatient-visits/call-next")
                            .header("Authorization", attendingOp)
                            .header("Idempotency-Key", "idem-mock-complete-call-2"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.registrationId", is("60002")))
                    .andExpect(jsonPath("$.data.status", is("IN_PROGRESS")));
        } finally {
            mockMvc.perform(post("/api/inpatient/v1/demo-auth/mock/reset")
                        .header(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, MOCK_SECRET))
                    .andExpect(status().isOk());
        }
    }

    /** 门诊开诊时段（上海 08:00–17:30），与种子队列锚定口径一致。 */
    private static boolean clinicOpen() {
        LocalTime now = LocalTime.now(ZoneId.of("Asia/Shanghai"));
        return !now.isBefore(LocalTime.of(8, 0)) && !now.isAfter(LocalTime.of(17, 30));
    }
}
