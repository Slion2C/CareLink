package com.carelink.inpatient.interfaces.rest;

import jakarta.validation.Valid;

import com.carelink.inpatient.application.common.PageResult;

import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ArchiveResult;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportEmrRequest;
import com.carelink.inpatient.application.emr.EmrArchiveModels.ExportResult;
import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrExportStore.ExportFile;
import com.carelink.inpatient.application.emr.EmrModels.AmendEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.ConflictResolveRequest;
import com.carelink.inpatient.application.emr.EmrModels.DraftSaveRequest;
import com.carelink.inpatient.application.emr.EmrModels.EmrConflict;
import com.carelink.inpatient.application.emr.EmrModels.EmrDiff;
import com.carelink.inpatient.application.emr.EmrModels.EmrEvidence;
import com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecordCreateRequest;
import com.carelink.inpatient.application.emr.EmrModels.EmrVersion;
import com.carelink.inpatient.application.emr.EmrModels.OutpatientEmrCreateRequest;
import com.carelink.inpatient.application.emr.EmrModels.PatientEmrTimeline;
import com.carelink.inpatient.application.emr.EmrModels.ReasonRequest;
import com.carelink.inpatient.application.emr.EmrModels.SignEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.SignResult;
import com.carelink.inpatient.application.emr.EmrModels.ValidateEmrRequest;
import com.carelink.inpatient.application.emr.EmrModels.ValidationResult;
import com.carelink.inpatient.application.emr.EmrModels.VersionedActionRequest;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/inpatient/v1")
public class EmrController {

    private final EmrQueryService queries;
    private final EmrCommandService commands;
    private final EmrArchiveService archives;

    public EmrController(EmrQueryService queries, EmrCommandService commands, EmrArchiveService archives) {
        this.queries = queries;
        this.commands = commands;
        this.archives = archives;
    }

    @GetMapping("/encounters/{encounterId}/emr-records")
    public ApiResponse<PageResult<EmrRecord>> listInpatient(
            @PathVariable String encounterId,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) LocalDate fromDate,
            @RequestParam(required = false) LocalDate toDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ok(queries.listInpatient(encounterId, recordType, status, fromDate, toDate, page, size));
    }

    @PostMapping("/encounters/{encounterId}/emr-records")
    public ResponseEntity<ApiResponse<EmrRecord>> createInpatient(
            @PathVariable String encounterId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) EmrRecordCreateRequest command
    ) {
        return created(commands.createInpatient(encounterId, idempotencyKey, command));
    }

    @GetMapping("/outpatient-visits/{registrationId}/emr-records")
    public ApiResponse<PageResult<EmrRecord>> listOutpatient(
            @PathVariable String registrationId,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ok(queries.listOutpatient(registrationId, recordType, status, page, size));
    }

    @PostMapping("/outpatient-visits/{registrationId}/emr-records")
    public ResponseEntity<ApiResponse<EmrRecord>> createOutpatient(
            @PathVariable String registrationId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) OutpatientEmrCreateRequest command
    ) {
        return created(commands.createOutpatient(registrationId, idempotencyKey, command));
    }

    @GetMapping("/emr-patients")
    public ApiResponse<List<EmrPatientBox>> myPatients() {
        return ok(queries.myPatients());
    }

    @GetMapping("/patients/{patientId}/emr-timeline")
    public ApiResponse<PatientEmrTimeline> patientTimeline(@PathVariable String patientId) {
        return ok(queries.patientTimeline(patientId));
    }

    @GetMapping("/emr-records/{recordId}")
    public ApiResponse<EmrRecord> get(@PathVariable String recordId) {
        return ok(queries.get(recordId));
    }

    @PutMapping("/emr-records/{recordId}/draft")
    public ApiResponse<EmrRecord> saveDraft(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) DraftSaveRequest command
    ) {
        return ok(commands.saveDraft(recordId, idempotencyKey, command));
    }

    @GetMapping("/emr-records/{recordId}/versions")
    public ApiResponse<List<EmrVersion>> versions(@PathVariable String recordId) {
        return ok(queries.versions(recordId));
    }

    @GetMapping("/emr-records/{recordId}/versions/{versionNo:\\d+}")
    public ApiResponse<EmrVersion> version(@PathVariable String recordId, @PathVariable int versionNo) {
        return ok(queries.version(recordId, versionNo));
    }

    @GetMapping("/emr-records/{recordId}/versions/diff")
    public ApiResponse<EmrDiff> diff(
            @PathVariable String recordId,
            @RequestParam int fromVersion,
            @RequestParam int toVersion
    ) {
        return ok(queries.diff(recordId, fromVersion, toVersion));
    }

    @GetMapping("/emr-records/{recordId}/evidence")
    public ApiResponse<List<EmrEvidence>> evidence(
            @PathVariable String recordId,
            @RequestParam(required = false) Integer versionNo
    ) {
        return ok(queries.evidence(recordId, versionNo));
    }

    @PostMapping("/emr-records/{recordId}/validate")
    public ApiResponse<ValidationResult> validate(
            @PathVariable String recordId,
            @RequestBody(required = false) ValidateEmrRequest command
    ) {
        return ok(commands.validate(recordId, command));
    }

    @PostMapping("/emr-records/{recordId}/submit-review")
    public ApiResponse<EmrRecord> submitReview(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ok(commands.submitReview(recordId, idempotencyKey, command));
    }

    /** D-05 作者撤回审签：PENDING_SIGN 锁定编辑，撤回草稿后才能修改。 */
    @PostMapping("/emr-records/{recordId}/withdraw-review")
    public ApiResponse<EmrRecord> withdrawReview(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) VersionedActionRequest command
    ) {
        return ok(commands.withdrawReview(recordId, idempotencyKey, command));
    }

    @PostMapping("/emr-records/{recordId}/sign")
    public ApiResponse<SignResult> sign(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) SignEmrRequest command
    ) {
        return ok(commands.sign(recordId, idempotencyKey, command));
    }

    @PostMapping("/emr-records/{recordId}/amend")
    public ApiResponse<EmrRecord> amend(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) AmendEmrRequest command
    ) {
        return ok(commands.amend(recordId, idempotencyKey, command));
    }

    @PostMapping("/emr-records/{recordId}/qc-return")
    public ApiResponse<EmrRecord> qcReturn(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ReasonRequest command
    ) {
        return ok(commands.qcReturn(recordId, idempotencyKey, command));
    }

    @GetMapping("/emr-records/{recordId}/conflicts")
    public ApiResponse<List<EmrConflict>> conflicts(@PathVariable String recordId) {
        return ok(queries.conflicts(recordId));
    }

    @PostMapping("/emr-records/{recordId}/archive")
    public ApiResponse<ArchiveResult> archive(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ArchiveEmrRequest command
    ) {
        return ok(archives.archive(recordId, idempotencyKey, command));
    }

    @PostMapping("/emr-records/{recordId}/export")
    public ApiResponse<ExportResult> export(
            @PathVariable String recordId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ExportEmrRequest command
    ) {
        return ok(archives.export(recordId, idempotencyKey, command));
    }

    @GetMapping("/emr-exports/{exportId}/download")
    public ResponseEntity<byte[]> download(@PathVariable String exportId) {
        ExportFile file = archives.download(exportId);
        MediaType mediaType = "application/json".equals(file.contentType())
                ? MediaType.APPLICATION_JSON
                : MediaType.APPLICATION_PDF;
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.fileName() + "\"")
                .body(file.content());
    }

    @PostMapping("/emr-conflicts/{conflictId}/resolve")
    public ApiResponse<EmrConflict> resolve(
            @PathVariable String conflictId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) ConflictResolveRequest command
    ) {
        return ok(commands.resolve(conflictId, idempotencyKey, command));
    }

    private <T> ApiResponse<T> ok(T data) {
        return ApiResponse.ok(data, TraceContext.currentTraceId());
    }

    private <T> ResponseEntity<ApiResponse<T>> created(T data) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ok(data));
    }
}
