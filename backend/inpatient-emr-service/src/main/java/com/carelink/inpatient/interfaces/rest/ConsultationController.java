package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.consultation.ConsultationCommandService;
import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationSaveRequest;
import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationView;
import com.carelink.inpatient.application.consultation.ConsultationQueryService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/inpatient/v1")
public class ConsultationController {

    private final ConsultationQueryService queries;
    private final ConsultationCommandService commands;

    public ConsultationController(ConsultationQueryService queries, ConsultationCommandService commands) {
        this.queries = queries;
        this.commands = commands;
    }

    @GetMapping("/outpatient-visits/{registrationId}/consultation")
    public ApiResponse<ConsultationView> outpatient(@PathVariable String registrationId) {
        return ok(queries.getOutpatient(registrationId));
    }

    @PutMapping("/outpatient-visits/{registrationId}/consultation")
    public ApiResponse<ConsultationView> saveOutpatient(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ConsultationSaveRequest command
    ) {
        return ok(commands.saveOutpatient(registrationId, idempotencyKey, command));
    }

    @GetMapping("/encounters/{encounterId}/consultation")
    public ApiResponse<ConsultationView> inpatient(@PathVariable String encounterId) {
        return ok(queries.getInpatient(encounterId));
    }

    @PutMapping("/encounters/{encounterId}/consultation")
    public ApiResponse<ConsultationView> saveInpatient(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ConsultationSaveRequest command
    ) {
        return ok(commands.saveInpatient(encounterId, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }
}
