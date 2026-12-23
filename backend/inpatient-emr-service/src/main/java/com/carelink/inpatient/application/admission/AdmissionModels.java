package com.carelink.inpatient.application.admission;

import java.time.OffsetDateTime;

/**
 * 模块 A 的请求与视图。字段对齐交接文档 4.5.2，并带回整数 version。
 */
public final class AdmissionModels {

    private AdmissionModels() {
    }

    public record CreateApplicationCommand(
            String patientId,
            String sourceVisitId,
            String sourceType,
            String targetDepartmentId,
            String preliminaryDiagnosisCode,
            String preliminaryDiagnosisName,
            String admissionReason,
            String priority,
            String expectedCareLevelId,
            String preferredRoomTypeId,
            Boolean isolationRequired,
            String isolationType,
            Boolean greenChannel,
            Boolean missingInfoFlag,
            String severity,
            String insuranceType,
            Boolean insuranceOverridden,
            String applicantDepartmentId,
            String sourceRegistrationId
    ) {
    }

    public record VersionedActionCommand(Long version, String comment) {
    }

    public record AcceptApplicationCommand(String targetWardId, String preferredBedId, String triageNote) {
    }

    public record ReasonCommand(String reason, Long version, String expectedStatus) {
    }

    public record AdmissionApplicationView(
            String applicationId,
            String applyNo,
            String patientId,
            String sourceVisitId,
            String sourceType,
            String applicantDoctorId,
            String applicantDepartmentId,
            String targetDepartmentId,
            String preliminaryDiagnosisCode,
            String preliminaryDiagnosisName,
            String admissionReason,
            String priority,
            String expectedCareLevelId,
            String preferredRoomTypeId,
            boolean isolationRequired,
            String isolationType,
            boolean greenChannel,
            boolean missingInfoFlag,
            String severity,
            String insuranceType,
            boolean insuranceOverridden,
            String status,
            String currentEncounterId,
            OffsetDateTime submittedAt,
            OffsetDateTime acceptedAt,
            String acceptedBy,
            String rejectReason,
            String cancelReason,
            String sourceRegistrationId,
            int version,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record AdmissionAcceptResult(
            String applicationId,
            String applyNo,
            String status,
            String inpatientNo,
            String encounterId,
            String encounterStatus
    ) {
    }
}
