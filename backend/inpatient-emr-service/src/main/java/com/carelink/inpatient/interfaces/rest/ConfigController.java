package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.config.ConfigModels.CareLevelCommand;
import com.carelink.inpatient.application.config.ConfigModels.CareLevelView;
import com.carelink.inpatient.application.config.ConfigModels.ClinicalPathwayCommand;
import com.carelink.inpatient.application.config.ConfigModels.ClinicalPathwayView;
import com.carelink.inpatient.application.config.ConfigModels.EmrTemplateCommand;
import com.carelink.inpatient.application.config.ConfigModels.EmrTemplateView;
import com.carelink.inpatient.application.config.ConfigModels.RoomTypeCommand;
import com.carelink.inpatient.application.config.ConfigModels.RoomTypeView;
import com.carelink.inpatient.application.config.DictionaryConfigService;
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
@RequestMapping("/api/inpatient/v1/config")
public class ConfigController {

    private final DictionaryConfigService dictionaries;

    public ConfigController(DictionaryConfigService dictionaries) {
        this.dictionaries = dictionaries;
    }

    @GetMapping("/room-types")
    public ApiResponse<List<RoomTypeView>> listRoomTypes() {
        return ok(dictionaries.listRoomTypes());
    }

    @PostMapping("/room-types")
    public ResponseEntity<ApiResponse<RoomTypeView>> createRoomType(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody RoomTypeCommand command
    ) {
        return created(dictionaries.createRoomType(idempotencyKey, command));
    }

    @PutMapping("/room-types/{roomTypeId}")
    public ApiResponse<RoomTypeView> updateRoomType(
            @PathVariable String roomTypeId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody RoomTypeCommand command
    ) {
        return ok(dictionaries.updateRoomType(roomTypeId, idempotencyKey, command));
    }

    @GetMapping("/care-levels")
    public ApiResponse<List<CareLevelView>> listCareLevels() {
        return ok(dictionaries.listCareLevels());
    }

    @PostMapping("/care-levels")
    public ResponseEntity<ApiResponse<CareLevelView>> createCareLevel(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CareLevelCommand command
    ) {
        return created(dictionaries.createCareLevel(idempotencyKey, command));
    }

    @PutMapping("/care-levels/{careLevelId}")
    public ApiResponse<CareLevelView> updateCareLevel(
            @PathVariable String careLevelId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CareLevelCommand command
    ) {
        return ok(dictionaries.updateCareLevel(careLevelId, idempotencyKey, command));
    }

    @GetMapping("/emr-templates")
    public ApiResponse<List<EmrTemplateView>> listTemplates(
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String status
    ) {
        return ok(dictionaries.listTemplates(recordType, status));
    }

    @PostMapping("/emr-templates")
    public ResponseEntity<ApiResponse<EmrTemplateView>> createTemplate(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody EmrTemplateCommand command
    ) {
        return created(dictionaries.createTemplate(idempotencyKey, command));
    }

    @PutMapping("/emr-templates/{templateId}")
    public ApiResponse<EmrTemplateView> updateTemplate(
            @PathVariable String templateId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody EmrTemplateCommand command
    ) {
        return ok(dictionaries.updateTemplate(templateId, idempotencyKey, command));
    }

    @GetMapping("/clinical-pathways")
    public ApiResponse<List<ClinicalPathwayView>> listPathways(
            @RequestParam(required = false) String diagnosisCode,
            @RequestParam(required = false) String status
    ) {
        return ok(dictionaries.listPathways(diagnosisCode, status));
    }

    @PostMapping("/clinical-pathways")
    public ResponseEntity<ApiResponse<ClinicalPathwayView>> createPathway(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ClinicalPathwayCommand command
    ) {
        return created(dictionaries.createPathway(idempotencyKey, command));
    }

    @PutMapping("/clinical-pathways/{pathwayId}")
    public ApiResponse<ClinicalPathwayView> updatePathway(
            @PathVariable String pathwayId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ClinicalPathwayCommand command
    ) {
        return ok(dictionaries.updatePathway(pathwayId, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

    private <T> ResponseEntity<ApiResponse<T>> created(T data) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ok(data));
    }
}
