package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.compensation.CompensationTaskService;
import com.carelink.inpatient.application.compensation.CompensationTaskService.CompensationTaskView;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 补偿死信管理入口（沈组本地增量）：死信列表 + 人工复活。
 * 权限 ADMIN 在应用层校验（CompensationTaskService），复活带审计日志；
 * 复活本身状态机幂等（非 FAILED 拒绝），不另设幂等键。
 */
@RestController
@RequestMapping("/api/inpatient/v1/admin/compensation-tasks")
public class CompensationAdminController {

    private final CompensationTaskService compensationTasks;

    public CompensationAdminController(CompensationTaskService compensationTasks) {
        this.compensationTasks = compensationTasks;
    }

    @GetMapping("/dead-letters")
    public ApiResponse<List<CompensationTaskView>> deadLetters(
            @RequestParam(required = false, defaultValue = "50") int limit) {
        return ok(compensationTasks.listDeadLetters(limit));
    }

    @PostMapping("/{taskId}/revive")
    public ApiResponse<CompensationTaskView> revive(@PathVariable long taskId) {
        return ok(compensationTasks.reviveDeadLetter(taskId));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

}
