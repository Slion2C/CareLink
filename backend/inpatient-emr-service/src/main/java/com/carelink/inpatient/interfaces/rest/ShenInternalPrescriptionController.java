package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.common.PageResult;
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

/**
 * 沈组对李组开放的处方/药房查询与回写内部接口：SH-RX-06/07、SH-CHK-04 及药房待入队补充分页查询。
 */
@RestController
@RequestMapping("/internal/shen/v1")
public class ShenInternalPrescriptionController {

    private final PrescriptionService prescriptions;

    public ShenInternalPrescriptionController(PrescriptionService prescriptions) {
        this.prescriptions = prescriptions;
    }

    @GetMapping("/pharmacy-check-ins")
    public ApiResponse<PageResult<PharmacyCheckInView>> listCheckIns(
            @RequestParam(required = false) String checkInStatus,
            @RequestParam(required = false) String pharmacyStatus,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ok(prescriptions.internalListCheckIns(checkInStatus, pharmacyStatus, page, size));
    }

    @GetMapping("/prescriptions/{prescriptionNo}")
    public ApiResponse<PrescriptionView> getPrescription(@PathVariable String prescriptionNo) {
        return ok(prescriptions.internalGetPrescription(prescriptionNo));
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
