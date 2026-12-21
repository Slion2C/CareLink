package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.ai.AiModels.ToolDescriptor;
import com.carelink.inpatient.application.ai.AiModels.ToolExecuteRequest;
import com.carelink.inpatient.application.ai.AiModels.ToolExecutionResult;
import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/internal/inpatient/v1")
public class InternalAiToolController {

    private final AiToolService tools;

    public InternalAiToolController(AiToolService tools) {
        this.tools = tools;
    }

    @GetMapping("/ai/tools")
    public ApiResponse<List<ToolDescriptor>> list() {
        return ApiResponse.ok(tools.list(), TraceContext.currentTraceId());
    }

    @PostMapping("/ai/tools/{toolName}:execute")
    public ApiResponse<ToolExecutionResult> execute(
            @PathVariable String toolName,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ToolExecuteRequest command
    ) {
        return ApiResponse.ok(tools.execute(toolName, idempotencyKey, command), TraceContext.currentTraceId());
    }
}
