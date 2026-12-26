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
            Integer workloadSnapshot,
            String reason
    ) {
        public DoctorAssignmentRequest(String doctorId, String role, String recommendationId, Integer workloadSnapshot) {
            this(doctorId, role, recommendationId, workloadSnapshot, null);
        }
    }

    /** D-13 拒接：原因必填。 */
    public record DoctorAssignmentRejectRequest(String reason, Long version) {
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
            int version,
            // D-13 主任确认/拒接留痕（追加字段）
            String reason,
            String confirmedBy,
            OffsetDateTime confirmedAt,
            String rejectedBy,
            OffsetDateTime rejectedAt,
            String rejectReason
    ) {
    }

    public record VersionedActionRequest(Long version, String comment) {
    }
}
