package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.outpatient.OutpatientCallService;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCallQueueView;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCallView;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.OutpatientCheckInView;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门诊签到与候诊叫号 N-01～N-08（N-07 过号恢复、N-08 确认到诊为沈组本地增量）。
 */
@RestController
@RequestMapping("/api/inpatient/v1/outpatient-visits")
public class OutpatientCallController {

    private final OutpatientCallService calls;

    public OutpatientCallController(OutpatientCallService calls) {
        this.calls = calls;
    }

    @PostMapping("/{registrationId}/check-in")
    public ApiResponse<OutpatientCheckInView> checkIn(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.checkIn(registrationId, idempotencyKey));
    }

    @GetMapping("/call-queue")
    public ApiResponse<OutpatientCallQueueView> callQueue(
            @RequestParam(required = false) String visitDate
    ) {
        return ok(calls.getCallQueue(visitDate));
    }

    @GetMapping("/by-patient")
    public ApiResponse<com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.RegistrationSummary> byPatient(
            @RequestParam String patientId
    ) {
        return ok(calls.findTodayRegistrationByPatient(patientId));
    }

    @PostMapping("/call-next")
    public ApiResponse<OutpatientCallView> callNext(
            @RequestParam(required = false) String visitDate,
            @RequestBody(required = false) CallNextRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        String effectiveDate = body != null && body.visitDate() != null ? body.visitDate() : visitDate;
        return ok(calls.callNext(effectiveDate, idempotencyKey));
    }

    @PostMapping("/{registrationId}/call")
    public ApiResponse<OutpatientCallView> call(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.callPatient(registrationId, idempotencyKey));
    }

    @PostMapping("/{registrationId}/skip")
    public ApiResponse<OutpatientCallView> skip(
            @PathVariable String registrationId,
            @RequestBody(required = false) SkipRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.skipPatient(registrationId, body == null ? null : body.reason(), idempotencyKey));
    }

    /** N-07 过号恢复：回到候诊队列尾部（新排队号），恢复后可叫号。 */
    @PostMapping("/{registrationId}/restore-skipped")
    public ApiResponse<OutpatientCallView> restoreSkipped(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.restoreSkipped(registrationId, idempotencyKey));
    }

    /** N-08 确认到诊：落库保存到诊时刻，重登录恢复。 */
    @PostMapping("/{registrationId}/confirm-arrival")
    public ApiResponse<OutpatientCallView> confirmArrival(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.confirmArrival(registrationId, idempotencyKey));
    }

    @PostMapping("/{registrationId}/complete")
    public ApiResponse<OutpatientCallView> complete(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.completeVisit(registrationId, idempotencyKey));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

    public record CallNextRequest(String visitDate) {
    }

    public record SkipRequest(String reason) {
    }
}
