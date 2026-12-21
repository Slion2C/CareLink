package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.safety.ClinicalSafetyModels.CriticalValueAckRequest;
import com.carelink.inpatient.application.safety.ClinicalSafetyModels.CriticalValueAlert;
import com.carelink.inpatient.application.safety.ClinicalSafetyModels.HandoverReport;
import com.carelink.inpatient.application.safety.CriticalValueService;
import com.carelink.inpatient.application.safety.HandoverService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 模块 L 危急值闭环与 SBAR 交接班（L-01～L-03）。
 */
@RestController
@RequestMapping("/api/inpatient/v1")
public class ClinicalSafetyController {

    private final CriticalValueService criticalValues;
    private final HandoverService handovers;

    public ClinicalSafetyController(CriticalValueService criticalValues, HandoverService handovers) {
        this.criticalValues = criticalValues;
        this.handovers = handovers;
    }

    @GetMapping("/wards/{wardId}/critical-values")
    public ApiResponse<List<CriticalValueAlert>> listCriticalValues(
            @PathVariable String wardId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String encounterId,
            @RequestParam(required = false) String sourceType
    ) {
        return ok(criticalValues.list(wardId, status, encounterId, sourceType));
    }

    @PostMapping("/critical-values/{alertId}/ack")
    public ApiResponse<CriticalValueAlert> acknowledge(
            @PathVariable String alertId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CriticalValueAckRequest command
    ) {
        return ok(criticalValues.ack(alertId, idempotencyKey, command));
    }

    @GetMapping("/wards/{wardId}/handover-report")
    public ApiResponse<HandoverReport> handoverReport(
            @PathVariable String wardId,
            @RequestParam(required = false) String shiftCode,
            @RequestParam(required = false) String date
    ) {
        return ok(handovers.report(wardId, shiftCode, date));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
