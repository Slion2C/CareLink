package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInListItemView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyStatusRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.application.prescription.PrescriptionService;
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
 * 沈组对李组开放的处方/药房查询与回写内部接口：SH-RX-06/07 与 SH-CHK-04。
 */
@RestController
@RequestMapping("/internal/shen/v1")
public class ShenInternalPrescriptionController {

    private final PrescriptionService prescriptions;

    public ShenInternalPrescriptionController(PrescriptionService prescriptions) {
        this.prescriptions = prescriptions;
    }

    @GetMapping("/prescriptions/{prescriptionNo}")
    public ApiResponse<PrescriptionView> getPrescription(@PathVariable String prescriptionNo) {
        return ok(prescriptions.internalGetPrescription(prescriptionNo));
    }

    /** 药房待入队处方列表：默认 CHECKED_IN，可选 pharmacyStatus / limit。 */
    @GetMapping("/pharmacy-check-ins")
    public ApiResponse<List<PharmacyCheckInListItemView>> pharmacyCheckIns(
            @RequestParam(required = false) String pharmacyStatus,
            @RequestParam(required = false) Integer limit
    ) {
        return ok(prescriptions.internalListPharmacyCheckIns(pharmacyStatus, limit));
    }

    @GetMapping("/prescriptions/{prescriptionNo}/check-in")
    public ApiResponse<PharmacyCheckInView> checkIn(@PathVariable String prescriptionNo) {
        return ok(prescriptions.internalGetCheckIn(prescriptionNo));
    }

    @PostMapping("/prescriptions/{prescriptionNo}/pharmacy-status")
    public ApiResponse<PrescriptionView> updatePharmacyStatus(
            @PathVariable String prescriptionNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) PharmacyStatusRequest command
    ) {
        return ok(prescriptions.updatePharmacyStatus(prescriptionNo, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
