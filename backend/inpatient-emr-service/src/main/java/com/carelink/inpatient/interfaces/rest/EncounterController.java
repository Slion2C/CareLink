package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.bed.BedModels.BedAssignment;
import com.carelink.inpatient.application.bed.BedModels.ReasonRequest;
import com.carelink.inpatient.application.encounter.EncounterCommandService;
import com.carelink.inpatient.application.encounter.EncounterModels.AdmitEncounterRequest;
import com.carelink.inpatient.application.encounter.EncounterModels.Encounter;
import com.carelink.inpatient.application.encounter.EncounterModels.InpatientSummary;
import com.carelink.inpatient.application.encounter.EncounterModels.TimelineEvent;
import com.carelink.inpatient.application.encounter.EncounterModels.TransferEncounterRequest;
import com.carelink.inpatient.application.encounter.EncounterQueryService;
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
@RequestMapping("/api/inpatient/v1/encounters")
public class EncounterController {

    private final EncounterQueryService queries;
    private final EncounterCommandService commands;

    public EncounterController(EncounterQueryService queries, EncounterCommandService commands) {
        this.queries = queries;
        this.commands = commands;
    }

    @GetMapping
    public ApiResponse<PageResult<Encounter>> list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String wardId,
            @RequestParam(required = false) String departmentId,
            @RequestParam(required = false) String attendingDoctorId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ApiResponse.ok(
                queries.list(status, wardId, departmentId, attendingDoctorId, keyword, page, size),
                TraceContext.currentTraceId()
        );
    }

    @GetMapping("/{encounterId}")
    public ApiResponse<Encounter> get(@PathVariable String encounterId) {
        return ApiResponse.ok(queries.get(encounterId), TraceContext.currentTraceId());
    }

    @PostMapping("/{encounterId}/admit")
    public ApiResponse<Encounter> admit(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) AdmitEncounterRequest command
    ) {
        return ApiResponse.ok(commands.admit(encounterId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PostMapping("/{encounterId}/transfer")
    public ApiResponse<Encounter> transfer(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) TransferEncounterRequest command
    ) {
        return ApiResponse.ok(commands.transfer(encounterId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @GetMapping("/{encounterId}/bed-assignments")
    public ApiResponse<List<BedAssignment>> bedAssignments(@PathVariable String encounterId) {
        return ApiResponse.ok(queries.bedAssignments(encounterId), TraceContext.currentTraceId());
    }

    @GetMapping("/{encounterId}/timeline")
    public ApiResponse<PageResult<TimelineEvent>> timeline(
            @PathVariable String encounterId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String eventType,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size
    ) {
        return ApiResponse.ok(
                queries.timeline(encounterId, from, to, eventType, page, size),
                TraceContext.currentTraceId()
        );
    }

    @GetMapping("/{encounterId}/summary")
    public ApiResponse<InpatientSummary> summary(@PathVariable String encounterId) {
        return ApiResponse.ok(queries.summary(encounterId), TraceContext.currentTraceId());
    }

    @PostMapping("/{encounterId}/reissue-inpatient-no")
    public ApiResponse<Encounter> reissue(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReasonRequest command
    ) {
        return ApiResponse.ok(commands.reissue(encounterId, idempotencyKey, command), TraceContext.currentTraceId());
    }
}
