package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.AiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointAiAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointNotificationAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutpatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 余组侧适配（沈组宽容解析/映射/降级）：科室 status、isPrimary、PatientBasic、
 * 通知模板与幂等键、AI requestId/降级、R026/R035、COM-08 钳制。
 */
class YuSideAdaptationTest {

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    void departmentEnabledAcceptsEnabledAndActiveAndStubUsesEnabled() {
        assertThat(new StaffPort.DepartmentBrief("1", "C", "科", null, "ENABLED").enabled()).isTrue();
        assertThat(new StaffPort.DepartmentBrief("1", "C", "科", null, "ACTIVE").enabled()).isTrue();
        assertThat(new StaffPort.DepartmentBrief("1", "C", "科", null, "DISABLED").enabled()).isFalse();
        assertThat(new StubStaffPort().getDepartment("1001").status()).isEqualTo("ENABLED");
    }

    @Test
    void doctorDepartmentAcceptsIsPrimaryAndPrimary() throws Exception {
        StaffPort.DoctorDepartment yu = mapper.readValue(
                "{\"departmentId\":\"1001\",\"departmentName\":\"心内科\",\"isPrimary\":true,\"outpatientEnabled\":true,\"extra\":1}",
                StaffPort.DoctorDepartment.class);
        assertThat(yu.primary()).isTrue();

        StaffPort.DoctorDepartment shen = mapper.readValue(
                "{\"departmentId\":\"1001\",\"departmentName\":\"心内科\",\"primary\":true}",
                StaffPort.DoctorDepartment.class);
        assertThat(shen.primary()).isTrue();
        assertThat(shen.outpatientEnabled()).isFalse();
    }

    @Test
    void patientBasicIgnoresExtraFieldsAndStubEnumsAlignWithDocs() throws Exception {
        PatientPort.PatientBasic basic = mapper.readValue(
                "{\"patientId\":\"10001\",\"patientName\":\"张\",\"gender\":\"MALE\","
                        + "\"insuranceType\":\"EMPLOYEE_MI\",\"allergyStatus\":\"HAS_ALLERGY\",\"unknown\":true}",
                PatientPort.PatientBasic.class);
        assertThat(basic.gender()).isEqualTo("MALE");
        assertThat(basic.insuranceType()).isEqualTo("EMPLOYEE_MI");

        var access = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
        StubPatientPort stub = new StubPatientPort();
        assertThat(stub.getPatientBasic("P-10001", access).gender()).isEqualTo("MALE");
        assertThat(stub.getPatientBasic("P-10001", access).insuranceType()).isEqualTo("EMPLOYEE_MI");
        assertThat(stub.getPatientBasic("10002", access).gender()).isEqualTo("FEMALE");
        assertThat(stub.getPatientBasic("P-UNKNOWN", access).gender()).isEqualTo("UNKNOWN");
        assertThat(stub.getPatientBasic("P-UNKNOWN", access).insuranceType()).isNull();
    }

    @Test
    void notificationDefaultKeyIsUniquePerEvent() {
        CommonInternalFeignClient common = mock(CommonInternalFeignClient.class);
        when(common.sendNotification(anyString(), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok", new NotificationPort.NotificationBatchResult(1, List.of()), "t", "2026-12-24T00:00:00Z"));
        JointNotificationAdapter adapter = new JointNotificationAdapter(common);

        adapter.sendBatch(List.of("2001"), NotificationPort.TEMPLATE_RX_RETURNED,
                Map.of("prescriptionNo", "RX-1"), NotificationPort.BIZ_TYPE_PRESCRIPTION, "9001");
        adapter.sendBatch(List.of("2001"), NotificationPort.TEMPLATE_RX_RETURNED,
                Map.of("prescriptionNo", "RX-1"), NotificationPort.BIZ_TYPE_PRESCRIPTION, "9001");

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<CommonInternalFeignClient.NotificationRequest> requests =
                ArgumentCaptor.forClass(CommonInternalFeignClient.NotificationRequest.class);
        verify(common, times(2)).sendNotification(keys.capture(), requests.capture());
        assertThat(keys.getAllValues()).doesNotHaveDuplicates();
        assertThat(requests.getAllValues()).allSatisfy(request -> {
            assertThat(request.templateCode()).isEqualTo("RX_RETURNED");
            assertThat(request.bizType()).isEqualTo("PRESCRIPTION");
        });
    }

    @Test
    void notificationUnknownTemplateMapsAndRejectedKnownTemplateDegrades() {
        CommonInternalFeignClient common = mock(CommonInternalFeignClient.class);
        when(common.sendNotification(anyString(), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok", new NotificationPort.NotificationBatchResult(1, List.of()), "t", "2026-12-24T00:00:00Z"));
        JointNotificationAdapter adapter = new JointNotificationAdapter(common);

        adapter.sendBatch(List.of("2001"), "SOME_NEW_TEMPLATE", Map.of(), "ORDER", "1", "key-unknown-1");
        ArgumentCaptor<CommonInternalFeignClient.NotificationRequest> captor =
                ArgumentCaptor.forClass(CommonInternalFeignClient.NotificationRequest.class);
        verify(common).sendNotification(anyString(), captor.capture());
        assertThat(captor.getValue().templateCode()).isEqualTo(NotificationPort.TEMPLATE_NURSING_TASK);
        assertThat(captor.getValue().params()).containsEntry("originalTemplateCode", "SOME_NEW_TEMPLATE");

        // 已知模板被余组 404 拒绝（未注册）时降级 NURSING_TASK 重发，不崩
        CommonInternalFeignClient rejecting = mock(CommonInternalFeignClient.class);
        when(rejecting.sendNotification(anyString(), any()))
                .thenThrow(new DomainExceptions.ResourceNotFoundException("模板不存在"))
                .thenReturn(new RemoteEnvelope<>(200, "ok",
                        new NotificationPort.NotificationBatchResult(1, List.of()), "t", "2026-12-24T00:00:00Z"));
        NotificationPort.NotificationBatchResult result = new JointNotificationAdapter(rejecting).sendBatch(
                List.of("2001"), NotificationPort.TEMPLATE_EMR_REVIEW, Map.of(), "EMR", "1", "key-review-1");
        assertThat(result.acceptedCount()).isEqualTo(1);
        verify(rejecting, times(2)).sendNotification(anyString(), any());
    }

    @Test
    void aiRequestIdUniquePerCallAndUnregisteredScenesDegrade() {
        AiInternalFeignClient ai = mock(AiInternalFeignClient.class);
        when(ai.structured(any())).thenAnswer(invocation -> {
            AiPort.AiStructuredRequest request = invocation.getArgument(0);
            return new RemoteEnvelope<>(200, "ok",
                    new AiPort.AiStructuredResponse(request.requestId(), "m", "1",
                            mapper.createObjectNode().put("reply", "ok")),
                    "t", "2026-12-24T00:00:00Z");
        });
        JointAiAdapter adapter = new JointAiAdapter(ai, mapper, (org.springframework.web.reactive.function.client.WebClient) null, "", "");

        adapter.structured(new AiPort.AiStructuredRequest(
                "trace-1", AiPort.InpatientAiScene.EMR_GENERATION, "1", mapper.createObjectNode()));
        adapter.structured(new AiPort.AiStructuredRequest(
                "trace-1", AiPort.InpatientAiScene.EMR_GENERATION, "1", mapper.createObjectNode()));

        ArgumentCaptor<AiPort.AiStructuredRequest> captor =
                ArgumentCaptor.forClass(AiPort.AiStructuredRequest.class);
        verify(ai, times(2)).structured(captor.capture());
        assertThat(captor.getAllValues()).extracting(AiPort.AiStructuredRequest::requestId)
                .doesNotHaveDuplicates()
                .doesNotContain("trace-1");

        // EMR_CHAT structured / NURSE_TASK_ASSIGN 未注册：joint 失败降级空 output，不抛错
        AiInternalFeignClient failing = mock(AiInternalFeignClient.class);
        when(failing.structured(any()))
                .thenThrow(new DomainExceptions.ResourceNotFoundException("场景未注册"));
        JointAiAdapter degrading = new JointAiAdapter(failing, mapper, (org.springframework.web.reactive.function.client.WebClient) null, "", "");
        AiPort.AiStructuredResponse chat = degrading.structured(new AiPort.AiStructuredRequest(
                "trace-1", AiPort.InpatientAiScene.EMR_CHAT, "1", mapper.createObjectNode()));
        assertThat(chat.output().isEmpty()).isTrue();
        AiPort.AiStructuredResponse nurse = degrading.structured(new AiPort.AiStructuredRequest(
                "trace-1", AiPort.InpatientAiScene.NURSE_TASK_ASSIGN, "1", mapper.createObjectNode()));
        assertThat(nurse.output().path("ranking").isMissingNode()).isTrue();

        // 已注册场景失败仍抛错（fail-closed）
        assertThatThrownBy(() -> degrading.structured(new AiPort.AiStructuredRequest(
                "trace-1", AiPort.InpatientAiScene.EMR_GENERATION, "1", mapper.createObjectNode())))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
    }

    @Test
    void r026MismatchByValidFalseAndR035PatientIdOptional() {
        RegistrationInternalFeignClient registration = mock(RegistrationInternalFeignClient.class);
        when(registration.visitValid(anyString(), anyString(), any())).thenReturn(new RemoteEnvelope<>(
                200, "ok",
                new OutpatientPort.VisitValidity(false, "60001", "10002", null, null,
                        LocalDate.of(2026, 12, 24), null, null),
                "t", "2026-12-24T00:00:00Z"));
        JointOutpatientAdapter adapter = new JointOutpatientAdapter(registration);

        // status 为空也不依赖 MISMATCH，valid=false 即错配
        assertThat(adapter.isVisitValid("60001", "10002", LocalDate.of(2026, 12, 24)).valid()).isFalse();

        // 第二阶段清单：R035 patientId 必传，缺失且本地队列无记录时明确报错不发请求
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> adapter.getRegistrationSummary("60001", null))
                .hasMessageContaining("patientId");
        when(registration.summary(anyString(), anyString())).thenReturn(new RemoteEnvelope<>(
                200, "ok",
                new OutpatientPort.RegistrationSummary("60001", "10001", "3001", "10",
                        LocalDate.of(2026, 12, 24), null, null, "CHECKED_IN"),
                "t", "2026-12-24T00:00:00Z"));
        assertThat(adapter.getRegistrationSummary("60001", "10001").patientId()).isEqualTo("10001");
    }

    @Test
    void com08PageSizeClampedTo100() {
        StaffPort.DoctorSearchQuery query = new StaffPort.DoctorSearchQuery(
                null, null, null, null, null, 0, 500);
        assertThat(query.page()).isEqualTo(1);
        assertThat(query.size()).isEqualTo(100);
        StaffPort.DoctorSearchQuery defaults = new StaffPort.DoctorSearchQuery(
                null, null, null, null, null, null, null);
        assertThat(defaults.page()).isEqualTo(1);
        assertThat(defaults.size()).isEqualTo(20);
    }
}
