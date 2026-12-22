package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.allergy.AllergyModels.InternalAllergyView;
import com.carelink.inpatient.application.allergy.AllergyService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 沈组对李组开放内部接口：SH-EMR-01 权威过敏史。
 */
@RestController
@RequestMapping("/internal/shen/v1")
public class ShenInternalEmrController {

    private final AllergyService allergies;

    public ShenInternalEmrController(AllergyService allergies) {
        this.allergies = allergies;
    }

    @GetMapping("/patients/{patientId}/allergies")
    public ApiResponse<InternalAllergyView> allergies(
            @PathVariable String patientId,
            @RequestParam(required = false) String purpose,
            @RequestParam(required = false) String registrationId
    ) {
        return ApiResponse.ok(
                allergies.internalGet(patientId, purpose, registrationId),
                TraceContext.currentTraceId()
        );
    }
}
