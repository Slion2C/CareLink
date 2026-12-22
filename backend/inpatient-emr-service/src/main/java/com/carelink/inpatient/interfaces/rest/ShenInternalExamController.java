package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.exam.ExamModels.ExamCheckInView;
import com.carelink.inpatient.application.exam.ExamModels.ExamExecutionRequest;
import com.carelink.inpatient.application.exam.ExamModels.ExamRequestView;
import com.carelink.inpatient.application.exam.ExamService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 沈组对李组开放内部接口：SH-CHK-02 分项签到查询与 SH-EXAM-05 执行结果回写。
 */
@RestController
@RequestMapping("/internal/shen/v1")
public class ShenInternalExamController {

    private final ExamService exams;

    public ShenInternalExamController(ExamService exams) {
        this.exams = exams;
    }

    @GetMapping("/exam-requests/{examRequestId}/check-in")
    public ApiResponse<ExamCheckInView> checkIn(@PathVariable String examRequestId) {
        return ApiResponse.ok(
                exams.internalGetCheckIn(examRequestId),
                TraceContext.currentTraceId()
        );
    }

    @PostMapping("/exam-requests/{examRequestId}/execution")
    public ApiResponse<ExamRequestView> execution(
            @PathVariable String examRequestId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ExamExecutionRequest command
    ) {
        return ApiResponse.ok(
                exams.internalExecution(examRequestId, idempotencyKey, command),
                TraceContext.currentTraceId()
        );
    }
}
