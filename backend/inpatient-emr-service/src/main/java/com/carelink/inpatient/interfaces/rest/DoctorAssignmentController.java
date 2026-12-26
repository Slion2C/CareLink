package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.doctor.DoctorAssignmentService;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignment;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignmentRejectRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignmentRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendation;
import com.carelink.inpatient.application.doctor.DoctorModels.DoctorRecommendationRequest;
import com.carelink.inpatient.application.doctor.DoctorModels.VersionedActionRequest;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/inpatient/v1")
public class DoctorAssignmentController {

    private final DoctorAssignmentService doctors;

    public DoctorAssignmentController(DoctorAssignmentService doctors) {
        this.doctors = doctors;
    }

    @PostMapping("/encounters/{encounterId}/doctor-recommendations")
    public ApiResponse<DoctorRecommendation> recommend(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) DoctorRecommendationRequest command
    ) {
        return ApiResponse.ok(doctors.recommend(encounterId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/doctor-assignments")
    public ResponseEntity<ApiResponse<DoctorAssignment>> assign(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) DoctorAssignmentRequest command
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(doctors.assign(encounterId, idempotencyKey, command), TraceContext.currentTraceId()));
    }

    @PostMapping("/doctor-assignments/{assignmentId}/accept")
    public ApiResponse<DoctorAssignment> accept(
            @PathVariable String assignmentId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ApiResponse.ok(doctors.accept(assignmentId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    /** D-13 主任确认待生效分配。 */
    @PostMapping("/doctor-assignments/{assignmentId}/confirm")
    public ApiResponse<DoctorAssignment> confirm(
            @PathVariable String assignmentId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ApiResponse.ok(doctors.confirm(assignmentId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    /** D-13 被分配医生拒接（原因必填，留痕后重新分配）。 */
    @PostMapping("/doctor-assignments/{assignmentId}/reject")
    public ApiResponse<DoctorAssignment> reject(
            @PathVariable String assignmentId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) DoctorAssignmentRejectRequest command
    ) {
        return ApiResponse.ok(doctors.reject(assignmentId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @GetMapping("/encounters/{encounterId}/doctor-assignments")
    public ApiResponse<List<DoctorAssignment>> history(@PathVariable String encounterId) {
        return ApiResponse.ok(doctors.history(encounterId), TraceContext.currentTraceId());
    }
}
