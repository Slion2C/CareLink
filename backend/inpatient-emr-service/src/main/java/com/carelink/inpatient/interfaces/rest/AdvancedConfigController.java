package com.carelink.inpatient.interfaces.rest;

import com.carelink.inpatient.application.config.AdvancedConfigModels.NurseZoneRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.NurseZoneView;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagKnowledgeDocRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagKnowledgeDocView;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagSkillRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.RagSkillView;
import com.carelink.inpatient.application.config.AdvancedConfigModels.WardFloorLayoutRequest;
import com.carelink.inpatient.application.config.AdvancedConfigModels.WardFloorLayoutView;
import com.carelink.inpatient.application.config.RagConfigService;
import com.carelink.inpatient.application.config.WardAdvancedConfigService;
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

/**
 * 模块 I 高级配置 I-16～I-26。
 */
@RestController
@RequestMapping("/api/inpatient/v1/config")
public class AdvancedConfigController {

    private final WardAdvancedConfigService wards;
    private final RagConfigService rag;

    public AdvancedConfigController(WardAdvancedConfigService wards, RagConfigService rag) {
        this.wards = wards;
        this.rag = rag;
    }

    @GetMapping("/wards/{wardId}/floor-layouts")
    public ApiResponse<List<WardFloorLayoutView>> listFloorLayouts(
            @PathVariable String wardId,
            @RequestParam(required = false) String floorCode
    ) {
        return ok(wards.listFloorLayouts(wardId, floorCode));
    }

    @PutMapping("/wards/{wardId}/floor-layouts/{floorCode}")
    public ApiResponse<WardFloorLayoutView> saveFloorLayout(
            @PathVariable String wardId,
            @PathVariable String floorCode,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) WardFloorLayoutRequest command
    ) {
        return ok(wards.saveFloorLayout(wardId, floorCode, idempotencyKey, command));
    }

    @GetMapping("/wards/{wardId}/nurse-zones")
    public ApiResponse<List<NurseZoneView>> listNurseZones(@PathVariable String wardId) {
        return ok(wards.listNurseZones(wardId));
    }

    @PostMapping("/wards/{wardId}/nurse-zones")
    public ResponseEntity<ApiResponse<NurseZoneView>> createNurseZone(
            @PathVariable String wardId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) NurseZoneRequest command
    ) {
        return created(wards.createNurseZone(wardId, idempotencyKey, command));
    }

    @PutMapping("/nurse-zones/{zoneId}")
    public ApiResponse<NurseZoneView> updateNurseZone(
            @PathVariable String zoneId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) NurseZoneRequest command
    ) {
        return ok(wards.updateNurseZone(zoneId, idempotencyKey, command));
    }

    @GetMapping("/rag-docs")
    public ApiResponse<List<RagKnowledgeDocView>> listRagDocs(
            @RequestParam(required = false) String sourceType,
            @RequestParam(required = false) String status
    ) {
        return ok(rag.listRagDocs(sourceType, status));
    }

    @PostMapping("/rag-docs")
    public ResponseEntity<ApiResponse<RagKnowledgeDocView>> createRagDoc(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) RagKnowledgeDocRequest command
    ) {
        return created(rag.createRagDoc(idempotencyKey, command));
    }

    @PutMapping("/rag-docs/{docId}")
    public ApiResponse<RagKnowledgeDocView> updateRagDoc(
            @PathVariable String docId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) RagKnowledgeDocRequest command
    ) {
        return ok(rag.updateRagDoc(docId, idempotencyKey, command));
    }

    @GetMapping("/rag-skills")
    public ApiResponse<List<RagSkillView>> listRagSkills() {
        return ok(rag.listRagSkills());
    }

    @PostMapping("/rag-skills")
    public ResponseEntity<ApiResponse<RagSkillView>> createRagSkill(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) RagSkillRequest command
    ) {
        return created(rag.createRagSkill(idempotencyKey, command));
    }

    @PutMapping("/rag-skills/{skillId}")
    public ApiResponse<RagSkillView> updateRagSkill(
            @PathVariable String skillId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) RagSkillRequest command
    ) {
        return ok(rag.updateRagSkill(skillId, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

    private <T> ResponseEntity<ApiResponse<T>> created(T data) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ok(data));
    }
}
