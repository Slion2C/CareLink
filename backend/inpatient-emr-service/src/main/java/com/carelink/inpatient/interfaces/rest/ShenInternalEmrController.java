package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.allergy.AllergyModels.InternalAllergyView;
import com.carelink.inpatient.application.allergy.AllergyService;
import com.carelink.inpatient.application.emr.InternalEmrShareModels.OutpatientEmrSummaryView;
import com.carelink.inpatient.application.emr.InternalEmrShareModels.PatientEmrHistoryItem;
import com.carelink.inpatient.application.emr.InternalEmrShareService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 沈组对李组开放内部接口：SH-EMR-01 权威过敏史、SH-EMR-02 门诊脱敏病历摘要、SH-EMR-03 历史病历摘要。
 */
@RestController
@RequestMapping("/internal/shen/v1")
public class ShenInternalEmrController {

    private final AllergyService allergies;
    private final InternalEmrShareService emrShare;

    public ShenInternalEmrController(AllergyService allergies, InternalEmrShareService emrShare) {
        this.allergies = allergies;
        this.emrShare = emrShare;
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

    @GetMapping("/outpatient-visits/{registrationId}/emr-summary")
    public ApiResponse<OutpatientEmrSummaryView> outpatientEmrSummary(
            @PathVariable String registrationId,
            @RequestParam(required = false) String purpose
    ) {
        return ApiResponse.ok(
                emrShare.outpatientSummary(registrationId, purpose),
                TraceContext.currentTraceId()
        );
    }

    @GetMapping("/patients/{patientId}/emr-history")
    public ApiResponse<List<PatientEmrHistoryItem>> patientEmrHistory(
            @PathVariable String patientId,
            @RequestParam(required = false) String purpose,
            @RequestParam(required = false) String registrationId,
            @RequestParam(required = false) String limit
    ) {
        return ApiResponse.ok(
                emrShare.patientHistory(patientId, purpose, registrationId, limit),
                TraceContext.currentTraceId()
        );
    }
}
