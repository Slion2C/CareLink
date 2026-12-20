package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.config.ConfigModels.BedView;
import com.carelink.inpatient.application.config.ConfigModels.WardCommand;
import com.carelink.inpatient.application.config.ConfigModels.WardLayoutCommand;
import com.carelink.inpatient.application.config.ConfigModels.WardLayoutView;
import com.carelink.inpatient.application.config.ConfigModels.WardView;
import com.carelink.inpatient.application.config.WardConfigService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/inpatient/v1")
public class WardController {

    private final WardConfigService wards;

    public WardController(WardConfigService wards) {
        this.wards = wards;
    }

    @GetMapping("/wards")
    public ApiResponse<List<WardView>> listWards(
            @RequestParam(required = false) String departmentId,
            @RequestParam(required = false) String status
    ) {
        return ApiResponse.ok(wards.listWards(departmentId, status), TraceContext.currentTraceId());
    }

    @GetMapping("/wards/{wardId}/beds")
    public ApiResponse<List<BedView>> listBeds(
            @PathVariable String wardId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String roomTypeId,
            @RequestParam(required = false) String bedType
    ) {
        return ApiResponse.ok(wards.listBeds(wardId, status, roomTypeId, bedType), TraceContext.currentTraceId());
    }

    @PostMapping("/config/wards")
    public ResponseEntity<ApiResponse<WardView>> createWard(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody WardCommand command
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(wards.createWard(idempotencyKey, command), TraceContext.currentTraceId()));
    }

    @PutMapping("/config/wards/{wardId}")
    public ApiResponse<WardView> updateWard(
            @PathVariable String wardId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody WardCommand command
    ) {
        return ApiResponse.ok(wards.updateWard(wardId, idempotencyKey, command), TraceContext.currentTraceId());
    }

    @PutMapping("/config/wards/{wardId}/layout")
    public ApiResponse<WardLayoutView> saveLayout(
            @PathVariable String wardId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody WardLayoutCommand command
    ) {
        return ApiResponse.ok(wards.saveLayout(wardId, idempotencyKey, command), TraceContext.currentTraceId());
    }
}
