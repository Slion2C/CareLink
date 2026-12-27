package com.carelink.inpatient.interfaces.rest;

import jakarta.validation.Valid;

import com.carelink.inpatient.application.exam.ExamModels.ExamCancelRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamCatalogPageView;
import com.carelink.inpatient.application.exam.ExamModels.ExamCheckInView;
import com.carelink.inpatient.application.exam.ExamModels.ExamOrderCreateRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamOrderView;
import com.carelink.inpatient.application.exam.ExamModels.ExamSubmitRequest;
import com.carelink.inpatient.application.exam.ExamService;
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
 * 门诊检查检验全闭环 Web 接口 SH-EXAM-01～04、SH-EXAM-06 与 SH-CHK-01。
 */
@RestController
@RequestMapping("/api/inpatient/v1")
public class OutpatientExamController {

    private final ExamService exams;

    public OutpatientExamController(ExamService exams) {
        this.exams = exams;
    }

    @GetMapping("/exam-orders/catalog")
    public ApiResponse<ExamCatalogPageView> catalog(
            @RequestParam(value = "techType", required = false) String techType,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size
    ) {
        return ok(exams.listExamCatalog(techType, keyword, enabled, page, size));
    }

    @PostMapping("/outpatient-visits/{registrationId}/exam-orders")
    public ResponseEntity<ApiResponse<ExamOrderView>> create(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) ExamOrderCreateRequest command
    ) {
        ExamOrderView view = exams.createExamOrder(registrationId, idempotencyKey, command);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(view, TraceContext.currentTraceId()));
    }

    @PostMapping("/exam-orders/{examOrderId}/submit")
    public ApiResponse<ExamOrderView> submit(
            @PathVariable String examOrderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ExamSubmitRequest command
    ) {
        return ok(exams.submitExamOrder(examOrderId, idempotencyKey, command));
    }

    @PostMapping("/exam-orders/{examOrderId}/sync-payment")
    public ApiResponse<ExamOrderView> syncPayment(
            @PathVariable String examOrderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(exams.syncPayment(examOrderId, idempotencyKey));
    }

    @GetMapping("/exam-orders/{examOrderId}")
    public ApiResponse<ExamOrderView> get(@PathVariable String examOrderId) {
        return ok(exams.getExamOrder(examOrderId));
    }

    /** 按挂号恢复检查单列表：刷新/重登后前端据此恢复展示与缴费核验/签到入口。 */
    @GetMapping("/outpatient-visits/{registrationId}/exam-orders")
    public ApiResponse<List<ExamOrderView>> listByRegistration(@PathVariable String registrationId) {
        return ok(exams.listByRegistration(registrationId));
    }

    @PostMapping("/exam-orders/{examOrderId}/cancel")
    public ApiResponse<ExamOrderView> cancel(
            @PathVariable String examOrderId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ExamCancelRequest command
    ) {
        return ok(exams.cancelExamOrder(examOrderId, idempotencyKey, command));
    }

    @PostMapping("/exam-requests/{examRequestId}/check-in")
    public ApiResponse<ExamCheckInView> checkIn(
            @PathVariable String examRequestId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        return ok(exams.checkInExamRequest(examRequestId, idempotencyKey));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
