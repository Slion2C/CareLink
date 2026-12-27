package com.carelink.inpatient.application.emr;

import jakarta.validation.constraints.Size;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public final class EmrModels {

    private EmrModels() {
    }

    public record EmrRecordCreateRequest(
            String templateId,
            String recordType,
            String title,
            LocalDate recordDate,
            Integer recordSeq,
            String creationSource
    ) {
    }

    public record OutpatientEmrCreateRequest(
            String patientId,
            String templateId,
            String recordType,
            String title,
            LocalDate recordDate,
            Integer recordSeq,
            String creationSource
    ) {
    }

    public record SectionInput(String code, String title, String content, JsonNode fields) {
    }

    public record DraftSaveRequest(Integer baseVersionNo, @Size(max = 100, message = "病历章节不能超过100个") List<SectionInput> sections, @Size(max = 1000, message = "变更原因不能超过1000字") String changeReason) {
    }

    public record AmendEmrRequest(Integer baseVersionNo, @Size(max = 1000, message = "变更原因不能超过1000字") String changeReason, @Size(max = 100, message = "病历章节不能超过100个") List<SectionInput> sections) {
    }

    public record VersionedActionRequest(Long version, String comment) {
    }

    public record SignEmrRequest(String versionId, String attestation, Boolean reviewed, String overrideReason) {
    }

    public record ValidateEmrRequest(String versionId) {
    }

    public record ReasonRequest(String reason, Long version, String expectedStatus) {
    }

    public record ConflictResolveRequest(Boolean applySuggestedFix, String note, Long version) {
    }

    public record EmrSection(
            String code,
            String title,
            String content,
            JsonNode fields,
            BigDecimal confidence,
            List<String> evidenceIds
    ) {
    }

    public record EmrRecord(
            String recordId,
            String recordNo,
            String emrCategory,
            String encounterId,
            String registrationId,
            String patientId,
            String recordType,
            String title,
            LocalDate recordDate,
            Integer recordSeq,
            String templateId,
            String templateVersion,
            String authorDoctorId,
            String departmentId,
            String status,
            String reviewStage,
            String dueRule,
            OffsetDateTime dueAt,
            String qcStatus,
            String qcReturnReason,
            boolean qcRevisionNotice,
            String currentVersionId,
            String creationSource,
            OffsetDateTime signedAt,
            String signedBy,
            OffsetDateTime archivedAt,
            Integer version,
            OffsetDateTime createdAt
    ) {
    }

    public record EmrVersion(
            String versionId,
            String recordId,
            int versionNo,
            List<EmrSection> sections,
            String contentHash,
            String source,
            String changeReason,
            String versionStatus,
            JsonNode diffSegmentsJson,
            String aiGenerationId,
            String basedOnVersionId,
            String createdBy,
            OffsetDateTime createdAt
    ) {
    }

    public record EmrDiff(String recordId, int fromVersion, int toVersion, List<EmrDiffChange> changes) {
    }

    public record EmrDiffChange(
            String sectionCode,
            String fieldCode,
            String changeType,
            JsonNode before,
            JsonNode after,
            List<String> sourceRefs
    ) {
    }

    public record EmrEvidence(
            String evidenceId,
            String versionId,
            String sectionCode,
            String fieldCode,
            String sourceType,
            String sourceId,
            String sourceVersion,
            String excerpt,
            BigDecimal confidence,
            String locator,
            String ragDocVersion,
            String supportStatus,
            String reviewStatus
    ) {
    }

    public record EmrConflict(
            String conflictId,
            String recordId,
            String versionId,
            String sectionCode,
            String wrongText,
            String sourceLabel,
            String actualFact,
            String suggestedFix,
            boolean resolved,
            String resolvedBy,
            OffsetDateTime resolvedAt,
            OffsetDateTime createdAt
    ) {
    }

    public record ValidationIssue(
            String code,
            String severity,
            String sectionCode,
            String fieldCode,
            String message,
            boolean blocking
    ) {
    }

    public record ValidationResult(
            String recordId,
            String versionId,
            boolean valid,
            int blockingCount,
            int warningCount,
            List<ValidationIssue> issues
    ) {
    }

    public record SignResult(
            String recordId,
            String versionId,
            String signatureId,
            String status,
            OffsetDateTime signedAt,
            String contentHash
    ) {
    }

    public record EmrPatientBox(
            String patientId, String patientName, String encounterId, String inpatientNo,
            String wardId, String bedId, String wardName, String bedNo,
            String admissionDiagnosisName, OffsetDateTime admissionTime,
            String status, String allergyStatus,
            int recordCount, LocalDate latestRecordDate, String latestRecordTitle,
            String latestRecordStatus, String latestRecordEmrCategory
    ) {
    }

    public record EmrTimelineItem(
            EmrRecord record,
            int latestVersionNo,
            List<EmrSection> sections,
            int unresolvedConflictCount,
            List<String> unresolvedConflictSummaries
    ) {
        public EmrTimelineItem {
            sections = sections == null ? List.of() : List.copyOf(sections);
            unresolvedConflictCount = Math.max(0, unresolvedConflictCount);
            unresolvedConflictSummaries = unresolvedConflictSummaries == null
                    ? List.of() : List.copyOf(unresolvedConflictSummaries);
        }

        public EmrTimelineItem(EmrRecord record, int latestVersionNo, List<EmrSection> sections) {
            this(record, latestVersionNo, sections, 0, List.of());
        }
    }

    public record PatientEmrTimeline(
            String patientId, String patientName, List<EmrTimelineItem> items
    ) {
        public PatientEmrTimeline {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
