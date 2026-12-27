package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.bed.BedAllocationService;
import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.bed.BedModels.BedAssignmentRequest;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendation;
import com.carelink.inpatient.application.bed.BedModels.BedRecommendationRequest;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.application.bed.BedModels.TemporaryBedRequest;
import com.carelink.inpatient.application.bed.BedModels.TransferRecommendation;
import com.carelink.inpatient.application.bed.BedModels.TransferRecommendationRequest;
import com.carelink.inpatient.application.bed.TransferRecommendationService;
import com.carelink.inpatient.application.config.ConfigModels.BedView;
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
public class BedAllocationController {

    private final BedAllocationService beds;
    private final TransferRecommendationService transferRecommendations;

    public BedAllocationController(BedAllocationService beds, TransferRecommendationService transferRecommendations) {
        this.beds = beds;
        this.transferRecommendations = transferRecommendations;
    }

    @GetMapping("/bed-availability")
    public ApiResponse<PageResult<BedView>> availability(
            @RequestParam(required = false) String departmentId,
            @RequestParam(required = false) String wardId,
            @RequestParam(required = false) String roomTypeId,
            @RequestParam(required = false) String careLevelId,
            @RequestParam(required = false) Boolean isolationRequired,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ApiResponse.ok(
                beds.availability(departmentId, wardId, roomTypeId, careLevelId, isolationRequired, page, size),
                TraceContext.currentTraceId()
        );
    }

    @PostMapping("/encounters/{encounterId}/bed-recommendations")
    public ApiResponse<BedRecommendation> recommend(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) BedRecommendationRequest command
    ) {
        return ApiResponse.ok(beds.recommend(encounterId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/transfer-recommendations")
    public ApiResponse<TransferRecommendation> transferRecommendations(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) TransferRecommendationRequest command
    ) {
        return ApiResponse.ok(
                transferRecommendations.recommend(encounterId, idempotencyKey, command),
                TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/bed-assignments")
    public ResponseEntity<ApiResponse<BedAssignment>> assign(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) BedAssignmentRequest command
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(beds.assign(encounterId, idempotencyKey, command), TraceContext.currentTraceId()));
    }

    @PostMapping("/bed-assignments/{assignmentId}/release")
    public ApiResponse<BedAssignment> release(
            @PathVariable String assignmentId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReasonRequest command
    ) {
        return ApiResponse.ok(beds.release(assignmentId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/wards/{wardId}/temporary-beds")
    public ResponseEntity<ApiResponse<BedView>> createTemporaryBed(
            @PathVariable String wardId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) TemporaryBedRequest command
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(beds.createTemporaryBed(wardId, idempotencyKey, command), TraceContext.currentTraceId()));
    }
}
