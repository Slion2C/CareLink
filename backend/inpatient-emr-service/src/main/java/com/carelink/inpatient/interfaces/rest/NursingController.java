package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.nursing.NursingCommandService;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.application.nursing.NursingModels.TaskAssignRequest;
import com.carelink.inpatient.application.nursing.NursingModels.TaskCompleteRequest;
import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.application.order.OrderModels.ReasonRequest;
import com.carelink.inpatient.application.order.OrderModels.VersionedActionRequest;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/inpatient/v1")
public class NursingController {

    private final NursingQueryService queries;
    private final NursingCommandService commands;
    private final NurseAssignmentRecommendService assignmentRecommend;

    public NursingController(NursingQueryService queries, NursingCommandService commands,
                             NurseAssignmentRecommendService assignmentRecommend) {
        this.queries = queries;
        this.commands = commands;
        this.assignmentRecommend = assignmentRecommend;
    }

    @GetMapping("/wards/{wardId}/nurse-assignment-recommendation")
    public ApiResponse<NurseAssignmentRecommendService.Recommendation> assignmentRecommendation(
            @PathVariable String wardId,
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String shiftCode,
            @RequestParam(required = false) String taskDescription
    ) {
        return ApiResponse.ok(assignmentRecommend.recommend(wardId, date, shiftCode, taskDescription), TraceContext.currentTraceId());
    }

    @GetMapping("/wards/{wardId}/nursing-tasks")
    public ApiResponse<PageResult<ExecutionTask>> list(
            @PathVariable String wardId,
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String shiftCode,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String nurseId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size
    ) {
        return ok(queries.list(wardId, date, shiftCode, status, nurseId, page, size));
    }

    @GetMapping("/wards/{wardId}/workload")
    public ApiResponse<List<NurseWorkload>> workload(
            @PathVariable String wardId,
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String shiftCode
    ) {
        return ok(queries.workload(wardId, date, shiftCode));
    }

    @PostMapping("/nursing-tasks/{taskId}/assign")
    public ApiResponse<ExecutionTask> assign(
            @PathVariable String taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) TaskAssignRequest command
    ) {
        return ok(commands.assign(taskId, idempotencyKey, command));
    }

    @PostMapping("/nursing-tasks/{taskId}/start")
    public ApiResponse<ExecutionTask> start(
            @PathVariable String taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ok(commands.start(taskId, idempotencyKey, command));
    }

    @PostMapping("/nursing-tasks/{taskId}/complete")
    public ApiResponse<ExecutionTask> complete(
            @PathVariable String taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) TaskCompleteRequest command
    ) {
        return ok(commands.complete(taskId, idempotencyKey, command));
    }

    @PostMapping("/nursing-tasks/{taskId}/skip")
    public ApiResponse<ExecutionTask> skip(
            @PathVariable String taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReasonRequest command
    ) {
        return ok(commands.skip(taskId, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
