package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.nursing.CareLevelAssessmentService;
import com.carelink.inpatient.application.nursing.CareLevelModels.CareLevelAssessmentRequest;
import com.carelink.inpatient.application.nursing.CareLevelModels.CareLevelAssessmentSummary;
import com.carelink.inpatient.application.nursing.CareLevelModels.CareLevelAssessmentView;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceConfirmRequest;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceConfirmResult;
import com.carelink.inpatient.application.nursing.CareLevelModels.ServiceRecommendation;
import com.carelink.inpatient.application.nursing.ServiceRecommendationService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase 4（issue #23）护理级别分期评估与按病情服务推荐。
 * 推荐只出草稿，确认才生成护理任务；忽略推荐即不调用 confirm，无需忽略接口。
 */
@RestController
@RequestMapping("/api/inpatient/v1")
public class CareLevelController {

    private final CareLevelAssessmentService assessments;
    private final ServiceRecommendationService recommendations;

    public CareLevelController(
            CareLevelAssessmentService assessments,
            ServiceRecommendationService recommendations
    ) {
        this.assessments = assessments;
        this.recommendations = recommendations;
    }

    @PostMapping("/encounters/{encounterId}/care-level-assessments")
    public ApiResponse<CareLevelAssessmentView> createAssessment(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CareLevelAssessmentRequest command
    ) {
        return ApiResponse.ok(
                assessments.create(encounterId, idempotencyKey, command),
                TraceContext.currentTraceId());
    }

    @GetMapping("/encounters/{encounterId}/care-level-assessments")
    public ApiResponse<CareLevelAssessmentSummary> assessmentSummary(@PathVariable String encounterId) {
        return ApiResponse.ok(assessments.summary(encounterId), TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/service-recommendations")
    public ApiResponse<ServiceRecommendation> serviceRecommendations(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) Object command
    ) {
        // 请求体可空 {}，当前无入参，忽略 body 内容。
        return ApiResponse.ok(
                recommendations.recommend(encounterId, idempotencyKey),
                TraceContext.currentTraceId());
    }

    @PostMapping("/encounters/{encounterId}/service-recommendations/confirm")
    public ApiResponse<ServiceConfirmResult> confirmServiceRecommendations(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ServiceConfirmRequest command
    ) {
        return ApiResponse.ok(
                recommendations.confirm(encounterId, idempotencyKey, command),
                TraceContext.currentTraceId());
    }
}
