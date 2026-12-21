package com.carelink.inpatient.application.emr;

import java.time.OffsetDateTime;

public final class EmrArchiveModels {

    private EmrArchiveModels() {
    }

    public record ArchiveEmrRequest(String versionId, String confirmationId, String archiveType) {
    }

    public record ArchiveResult(
            String archiveId,
            String archiveNo,
            String recordId,
            String versionId,
            String contentHash,
            String archiveType,
            String status,
            String fileId,
            String toolCallId,
            OffsetDateTime archivedAt,
            String supersededByArchiveId,
            boolean qcRevisionNotice
    ) {
    }

    public record ArchiveProposal(
            String confirmationId,
            String toolCallId,
            String status,
            boolean requiresConfirmation
    ) {
    }

    public record ExportEmrRequest(String versionId, String format, Boolean includeEvidence) {
    }

    public record ExportResult(
            String exportId,
            String recordId,
            String versionId,
            String format,
            String fileName,
            String downloadUrl,
            OffsetDateTime expiresAt
    ) {
    }
}
