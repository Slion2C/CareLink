package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCallDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCallQueueDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.OutpatientCheckInDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.PayerAccountDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallModels.RegistrationSummaryDto;
import com.carelink.inpatient.application.outpatient.OutpatientCallService;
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

    /**
     * N-01 签到双通道：医生代签不带 patientId；患者自助签到带本人 patientId
     * （query 或 body 均可），服务端经本人关系校验后放行。
     */
    @PostMapping("/{registrationId}/check-in")
    public ApiResponse<OutpatientCheckInDto> checkIn(
            @PathVariable String registrationId,
            @RequestParam(required = false) String patientId,
            @RequestBody(required = false) CheckInRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        String pid = patientId != null && !patientId.isBlank() ? patientId
                : body == null ? null : body.patientId();
        return ok(calls.checkIn(registrationId, pid, idempotencyKey));
    }

    public record CheckInRequest(String patientId) {
    }

    @GetMapping("/call-queue")
    public ApiResponse<OutpatientCallQueueDto> callQueue(
            @RequestParam(required = false) String visitDate
    ) {
        return ok(calls.getCallQueue(visitDate));
    }

    @GetMapping("/by-patient")
    public ApiResponse<RegistrationSummaryDto> byPatient(
            @RequestParam String patientId
    ) {
        return ok(calls.findTodayRegistrationByPatient(patientId));
    }

    /** 付款账号自动填入：按挂号/患者解析，查不到返回空 payerUserId 由前端手填。 */
    @GetMapping("/payer-account")
    public ApiResponse<PayerAccountDto> payerAccount(
            @RequestParam String registrationId,
            @RequestParam String patientId
    ) {
        return ok(calls.resolvePayerAccount(registrationId, patientId));
    }

    @PostMapping("/call-next")
    public ApiResponse<OutpatientCallDto> callNext(
            @RequestParam(required = false) String visitDate,
            @RequestBody(required = false) CallNextRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        String effectiveDate = body != null && body.visitDate() != null ? body.visitDate() : visitDate;
        return ok(calls.callNext(effectiveDate, idempotencyKey));
    }

    @PostMapping("/{registrationId}/call")
    public ApiResponse<OutpatientCallDto> call(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.callPatient(registrationId, idempotencyKey));
    }

    @PostMapping("/{registrationId}/skip")
    public ApiResponse<OutpatientCallDto> skip(
            @PathVariable String registrationId,
            @RequestBody(required = false) SkipRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.skipPatient(registrationId, body == null ? null : body.reason(), idempotencyKey));
    }

    /** N-07 过号恢复：回到候诊队列尾部（新排队号），恢复后可叫号。 */
    @PostMapping("/{registrationId}/restore-skipped")
    public ApiResponse<OutpatientCallDto> restoreSkipped(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.restoreSkipped(registrationId, idempotencyKey));
    }

    /** N-08 确认到诊：落库保存到诊时刻，重登录恢复。 */
    @PostMapping("/{registrationId}/confirm-arrival")
    public ApiResponse<OutpatientCallDto> confirmArrival(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(calls.confirmArrival(registrationId, idempotencyKey));
    }

    @PostMapping("/{registrationId}/complete")
    public ApiResponse<OutpatientCallDto> complete(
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
