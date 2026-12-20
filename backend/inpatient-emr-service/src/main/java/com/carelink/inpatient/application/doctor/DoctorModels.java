package com.carelink.inpatient.application.doctor;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

public final class DoctorModels {

    private DoctorModels() {
    }

    public record DoctorRecommendationRequest(
            String departmentId,
            String specialtyCode,
            Boolean includeWorkload
    ) {
    }

    public record DoctorCandidate(
            int rank,
            String doctorId,
            String doctorName,
            String departmentId,
            String title,
            List<String> specialtyMatch,
            Integer activePatientCount,
            int score,
            List<String> reasons
    ) {
    }

    public record DoctorRecommendation(
            String recommendationId,
            String encounterId,
            List<DoctorCandidate> candidates,
            OffsetDateTime expiresAt,
            BigDecimal confidence
    ) {
    }

    public record DoctorAssignmentRequest(
            String doctorId,
            String role,
            String recommendationId,
            Integer workloadSnapshot
    ) {
    }

    public record DoctorAssignment(
            String assignmentId,
            String encounterId,
            String doctorId,
            String doctorName,
            String role,
            String status,
            String source,
            String assignedBy,
            OffsetDateTime assignedAt,
            OffsetDateTime endedAt,
            int version
    ) {
    }

    public record VersionedActionRequest(Long version, String comment) {
    }
}
