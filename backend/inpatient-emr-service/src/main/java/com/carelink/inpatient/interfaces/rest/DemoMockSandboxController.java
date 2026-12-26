package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.demo.DemoMockSandboxModels.CompleteVisitCommand;
import com.carelink.inpatient.application.demo.DemoMockSandboxModels.ExamCompleteCommand;
import com.carelink.inpatient.application.demo.DemoMockSandboxModels.MockScenarioView;
import com.carelink.inpatient.application.demo.DemoMockSandboxModels.PayOrderStatusDto;
import com.carelink.inpatient.application.demo.DemoMockSandboxModels.PharmacyEventCommand;
import com.carelink.inpatient.application.demo.DemoMockSandboxModels.SimulateArrivalCommand;
import com.carelink.inpatient.application.demo.DemoMockSandboxService;
import com.carelink.inpatient.application.exam.ExamModels.ExamRequestView;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCallDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCheckInDto;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.function.Supplier;

/**
 * 仅本地演示 + local-stub 模式装配的虚拟联调薄壳端点，路由位于 /demo-auth/mock/**。
 */
@RestController
@RequestMapping("/api/inpatient/v1/demo-auth/mock")
@ConditionalOnProperty(name = "carelink.security.demo-auth-enabled", havingValue = "true")
@ConditionalOnExpression("'${carelink.integration.mode:local-stub}' == 'local-stub'")
public class DemoMockSandboxController {

    private final DemoMockSandboxService service;

    public DemoMockSandboxController(DemoMockSandboxService service) {
        this.service = service;
    }

    @GetMapping("/scenarios")
    public ApiResponse<MockScenarioView> scenarios() {
        return ok(service.scenarios());
    }

    @PostMapping("/outpatient-visits/simulate-arrival")
    public ApiResponse<OutpatientCheckInDto> simulateArrival(
            @RequestBody(required = false) SimulateArrivalCommand command
    ) {
        return ok(service.simulateArrival(command));
    }

    @PostMapping("/outpatient-visits/{registrationId}/complete")
    public ApiResponse<OutpatientCallDto> completeOutpatientVisit(
            @PathVariable String registrationId,
            @RequestBody(required = false) CompleteVisitCommand command
    ) {
        return ok(service.completeOutpatientVisit(registrationId, command));
    }

    @PostMapping("/pay-orders/{payOrderNo}/pay")
    public ApiResponse<PayOrderStatusDto> payOrder(@PathVariable String payOrderNo) {
        return ok(service.payOrder(payOrderNo));
    }

    @PostMapping("/exam-requests/{examRequestId}/complete")
    public ApiResponse<ExamRequestView> completeExamRequest(
            @PathVariable String examRequestId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ExamCompleteCommand command
    ) {
        return ok(service.completeExamRequest(examRequestId, idempotencyKey, command));
    }

    @PostMapping("/prescriptions/{prescriptionNo}/pharmacy-event")
    public ApiResponse<PrescriptionView> pharmacyEvent(
            @PathVariable String prescriptionNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) PharmacyEventCommand command
    ) {
        return ok(service.pharmacyEvent(prescriptionNo, idempotencyKey, command));
    }

    @PostMapping("/reset")
    public ApiResponse<MockScenarioView> reset() {
        return ok(service.reset());
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

    /**
     * 兼容既有单测：直接委派服务层临时切换内部服务身份并还原 SecurityContext。
     */
    public static <T> T withServiceActor(Set<String> scopes, Supplier<T> action) {
        return DemoMockSandboxService.withServiceActor(scopes, action);
    }
}
