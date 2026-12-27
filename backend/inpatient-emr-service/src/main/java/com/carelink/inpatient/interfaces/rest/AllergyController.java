package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.allergy.AllergyModels.AllergyCreateRequest;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyCreateView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyEventView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyProfileView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyReviewRequest;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyReviewView;
import com.carelink.inpatient.application.allergy.AllergyModels.AllergyUpdateRequest;
import com.carelink.inpatient.application.allergy.AllergyService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 过敏史主域 Web 接口 ALG-01～ALG-05。
 */
@RestController
@RequestMapping("/api/inpatient/v1/patients/{patientId}/allergies")
public class AllergyController {

    private final AllergyService allergies;

    public AllergyController(AllergyService allergies) {
        this.allergies = allergies;
    }

    @GetMapping
    public ApiResponse<AllergyProfileView> getProfile(
            @PathVariable String patientId,
            @RequestParam(required = false) String purpose,
            @RequestParam(required = false) String encounterId,
            @RequestParam(required = false) String registrationId,
            @RequestParam(required = false) String applicationId
    ) {
        return ok(allergies.getProfile(patientId, purpose, encounterId, registrationId, applicationId));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<AllergyCreateView>> create(
            @PathVariable String patientId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) AllergyCreateRequest command
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ok(allergies.create(patientId, idempotencyKey, command)));
    }

    @PatchMapping("/review")
    public ApiResponse<AllergyReviewView> review(
            @PathVariable String patientId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) AllergyReviewRequest command
    ) {
        return ok(allergies.review(patientId, idempotencyKey, command));
    }

    @PatchMapping("/{allergyId}")
    public ApiResponse<AllergyProfileView> update(
            @PathVariable String patientId,
            @PathVariable String allergyId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) AllergyUpdateRequest command
    ) {
        return ok(allergies.update(patientId, allergyId, idempotencyKey, command));
    }

    @GetMapping("/history")
    public ApiResponse<PageResult<AllergyEventView>> history(
            @PathVariable String patientId,
            @RequestParam(required = false) String allergyId,
            @RequestParam(required = false) String purpose,
            @RequestParam(required = false) String encounterId,
            @RequestParam(required = false) String registrationId,
            @RequestParam(required = false) String applicationId,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        return ok(allergies.history(
                patientId, allergyId, purpose, encounterId, registrationId, applicationId, page, size));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
