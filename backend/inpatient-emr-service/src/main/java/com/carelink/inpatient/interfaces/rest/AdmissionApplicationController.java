package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.admission.AdmissionApplicationService;
import com.carelink.inpatient.application.admission.AdmissionModels.AcceptApplicationCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.AdmissionAcceptResult;
import com.carelink.inpatient.application.admission.AdmissionModels.AdmissionApplicationView;
import com.carelink.inpatient.application.admission.AdmissionModels.CreateApplicationCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.PlacementRecommendation;
import com.carelink.inpatient.application.admission.AdmissionModels.PlacementRecommendationRequest;
import com.carelink.inpatient.application.admission.AdmissionModels.ReasonCommand;
import com.carelink.inpatient.application.admission.AdmissionModels.VersionedActionCommand;
import com.carelink.inpatient.application.admission.AdmissionPlacementService;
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
@RequestMapping("/api/inpatient/v1/admission-applications")
public class AdmissionApplicationController {

    private final AdmissionApplicationService applications;
    private final AdmissionPlacementService placements;

    public AdmissionApplicationController(AdmissionApplicationService applications,
                                          AdmissionPlacementService placements) {
        this.applications = applications;
        this.placements = placements;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<AdmissionApplicationView>> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateApplicationCommand command
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(applications.create(idempotencyKey, command), TraceContext.currentTraceId()));
    }

    @GetMapping
    public ApiResponse<PageResult<AdmissionApplicationView>> list(
            @RequestParam(required = false) String patientId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String targetDepartmentId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ApiResponse.ok(
                applications.list(patientId, status, targetDepartmentId, keyword, page, size),
                TraceContext.currentTraceId()
        );
    }

    @GetMapping("/{applicationId}")
    public ApiResponse<AdmissionApplicationView> get(@PathVariable String applicationId) {
        return ApiResponse.ok(applications.get(applicationId), TraceContext.currentTraceId());
    }

    @PostMapping("/{applicationId}/submit")
    public ApiResponse<AdmissionApplicationView> submit(
            @PathVariable String applicationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody VersionedActionCommand command
    ) {
        return ApiResponse.ok(applications.submit(applicationId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/{applicationId}/placement-recommendations")
    public ApiResponse<PlacementRecommendation> placementRecommendations(
            @PathVariable String applicationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) PlacementRecommendationRequest command
    ) {
        return ApiResponse.ok(placements.recommend(applicationId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/{applicationId}/accept")
    public ApiResponse<AdmissionAcceptResult> accept(
            @PathVariable String applicationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody AcceptApplicationCommand command
    ) {
        return ApiResponse.ok(applications.accept(applicationId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/{applicationId}/reject")
    public ApiResponse<AdmissionApplicationView> reject(
            @PathVariable String applicationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ReasonCommand command
    ) {
        return ApiResponse.ok(applications.reject(applicationId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/{applicationId}/cancel")
    public ApiResponse<AdmissionApplicationView> cancel(
            @PathVariable String applicationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ReasonCommand command
    ) {
        return ApiResponse.ok(applications.cancel(applicationId, idempotencyKey, command), TraceContext.currentTraceId());
    }
}
