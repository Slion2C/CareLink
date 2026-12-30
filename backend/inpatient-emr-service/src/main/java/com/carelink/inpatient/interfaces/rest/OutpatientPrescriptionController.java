package com.carelink.inpatient.interfaces.rest;

import jakarta.validation.Valid;

import com.carelink.inpatient.application.prescription.PrescriptionModels.ArchivePrescriptionEmrView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CancelPrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.CreatePrescriptionRequest;
import com.carelink.inpatient.application.prescription.PrescriptionModels.DrugCatalogItemView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PharmacyCheckInView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionAdviceView;
import com.carelink.inpatient.application.prescription.PrescriptionModels.PrescriptionView;
import com.carelink.inpatient.application.prescription.PrescriptionService;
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

import java.util.List;

/**
 * 门诊处方与药房签到 Web 接口：SH-RX-01~05 与 SH-CHK-03。
 */
@RestController
@RequestMapping("/api/inpatient/v1")
public class OutpatientPrescriptionController {

    private final PrescriptionService prescriptions;

    public OutpatientPrescriptionController(PrescriptionService prescriptions) {
        this.prescriptions = prescriptions;
    }

    @GetMapping("/prescriptions/drugs")
    public ApiResponse<List<DrugCatalogItemView>> listDrugs(
            @RequestParam(value = "keyword", required = false) String keyword
    ) {
        return ok(prescriptions.listDrugCatalog(keyword));
    }

    /** 保存前审核建议：不建处方，医生看完建议后仍走下方保存接口。 */
    @PostMapping("/outpatient-visits/{registrationId}/prescriptions/advice")
    public ApiResponse<PrescriptionAdviceView> advice(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CreatePrescriptionRequest command
    ) {
        return ok(prescriptions.prescriptionAdvice(registrationId, idempotencyKey, command));
    }

    @PostMapping("/outpatient-visits/{registrationId}/prescriptions")
    public ResponseEntity<ApiResponse<PrescriptionView>> create(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CreatePrescriptionRequest command
    ) {
        PrescriptionView view = prescriptions.createPrescription(registrationId, idempotencyKey, command);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(view, TraceContext.currentTraceId()));
    }

    @GetMapping("/prescriptions/{prescriptionId}")
    public ApiResponse<PrescriptionView> get(@PathVariable String prescriptionId) {
        return ok(prescriptions.getPrescription(prescriptionId));
    }

    @GetMapping("/outpatient-visits/{registrationId}/prescriptions")
    public ApiResponse<List<PrescriptionView>> listByRegistration(@PathVariable String registrationId) {
        return ok(prescriptions.listByRegistration(registrationId));
    }

    @PostMapping("/prescriptions/{prescriptionId}/cancel")
    public ApiResponse<PrescriptionView> cancel(
            @PathVariable String prescriptionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CancelPrescriptionRequest command
    ) {
        return ok(prescriptions.cancelPrescription(prescriptionId, idempotencyKey, command));
    }

    @PostMapping("/prescriptions/{prescriptionId}/archive-emr")
    public ApiResponse<ArchivePrescriptionEmrView> archiveEmr(
            @PathVariable String prescriptionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(prescriptions.archivePrescriptionEmr(prescriptionId, idempotencyKey));
    }

    @PostMapping("/prescriptions/{prescriptionNo}/check-in")
    public ApiResponse<PharmacyCheckInView> checkIn(
            @PathVariable String prescriptionNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(prescriptions.checkInPrescription(prescriptionNo, idempotencyKey));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
