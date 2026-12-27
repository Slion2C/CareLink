package com.carelink.inpatient.interfaces.rest;

import jakarta.validation.Valid;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.discharge.DischargeModels.AccountSummary;
import com.carelink.inpatient.application.discharge.DischargeModels.AdjustChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.CancelDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeGenerateResult;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeItem;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeSubmitResult;
import com.carelink.inpatient.application.discharge.DischargeModels.CompleteDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.DischargeProcess;
import com.carelink.inpatient.application.discharge.DischargeModels.GenerateChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.InitiateDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.SubmitChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.VoidChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/inpatient/v1")
public class DischargeChargeController {

    private final DischargeService discharges;
    private final ChargeService charges;

    public DischargeChargeController(DischargeService discharges, ChargeService charges) {
        this.discharges = discharges;
        this.charges = charges;
    }

    @PostMapping("/encounters/{encounterId}/discharge")
    public ResponseEntity<ApiResponse<DischargeProcess>> initiate(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) InitiateDischargeRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(discharges.initiate(encounterId, idempotencyKey, request), TraceContext.currentTraceId()));
    }

    @GetMapping("/discharges/{dischargeId}")
    public ApiResponse<DischargeProcess> get(@PathVariable String dischargeId) {
        return ApiResponse.ok(discharges.get(dischargeId), TraceContext.currentTraceId());
    }

    @GetMapping("/encounters/{encounterId}/discharge")
    public ApiResponse<DischargeProcess> getByEncounter(@PathVariable String encounterId) {
        return ApiResponse.ok(discharges.getByEncounter(encounterId), TraceContext.currentTraceId());
    }

    @PostMapping("/discharges/{dischargeId}/complete")
    public ApiResponse<DischargeProcess> complete(
            @PathVariable String dischargeId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CompleteDischargeRequest request
    ) {
        return ApiResponse.ok(discharges.complete(dischargeId, idempotencyKey, request), TraceContext.currentTraceId());
    }

    @PostMapping("/discharges/{dischargeId}/cancel")
    public ApiResponse<DischargeProcess> cancel(
            @PathVariable String dischargeId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CancelDischargeRequest request
    ) {
        return ApiResponse.ok(discharges.cancel(dischargeId, idempotencyKey, request), TraceContext.currentTraceId());
    }

    @GetMapping("/encounters/{encounterId}/charges")
    public ApiResponse<PageResult<ChargeItem>> listCharges(
            @PathVariable String encounterId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size
    ) {
        return ApiResponse.ok(charges.list(encounterId, status, page, size), TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/charges/generate")
    public ApiResponse<ChargeGenerateResult> generate(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) GenerateChargeRequest request
    ) {
        return ApiResponse.ok(charges.generate(encounterId, idempotencyKey, request), TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/charges/submit")
    public ApiResponse<ChargeSubmitResult> submit(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) SubmitChargeRequest request
    ) {
        return ApiResponse.ok(charges.submit(encounterId, idempotencyKey, request), TraceContext.currentTraceId());
    }

    @GetMapping("/encounters/{encounterId}/account")
    public ApiResponse<AccountSummary> account(@PathVariable String encounterId) {
        return ApiResponse.ok(charges.account(encounterId), TraceContext.currentTraceId());
    }

    @PostMapping("/charges/{chargeId}/void")
    public ApiResponse<ChargeItem> voidCharge(
            @PathVariable String chargeId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VoidChargeRequest request
    ) {
        return ApiResponse.ok(charges.voidCharge(chargeId, idempotencyKey, request), TraceContext.currentTraceId());
    }

    @PostMapping("/charges/{chargeId}/adjust")
    public ApiResponse<ChargeItem> adjust(
            @PathVariable String chargeId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) AdjustChargeRequest request
    ) {
        return ApiResponse.ok(charges.adjust(chargeId, idempotencyKey, request), TraceContext.currentTraceId());
    }
}
