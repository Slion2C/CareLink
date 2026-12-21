package com.carelink.inpatient.application.consultation;

import java.time.OffsetDateTime;

public final class ConsultationModels {

    private ConsultationModels() {
    }

    public record ConsultationSaveRequest(
            String chiefComplaint,
            String presentIllness,
            String pastHistory,
            String physicalExam,
            String initialDiagnosis,
            String note,
            Long version
    ) {
    }

    public record ConsultationView(
            String consultationId,
            String consultationNo,
            String emrCategory,
            String encounterId,
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            String chiefComplaint,
            String presentIllness,
            String pastHistory,
            String physicalExam,
            String initialDiagnosis,
            String note,
            String status,
            String emrRecordId,
            String aiGenerationId,
            Integer version,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }
}
