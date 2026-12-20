package com.carelink.inpatient.application.bed;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

public final class BedModels {

    private BedModels() {
    }

    public record BedRecommendationRequest(
            String careLevelId,
            String roomTypePreferenceId,
            Boolean isolationRequired,
            String isolationType,
            Boolean preferCostEfficient,
            String expectedAdmissionTime
    ) {
    }

    public record BedCandidate(
            int rank,
            String bedId,
            String bedCode,
            String roomId,
            String roomNo,
            String wardId,
            String roomType,
            int score,
            List<String> reasons,
            List<String> hardConstraints,
            BigDecimal estimatedDailyFee
    ) {
    }

    public record BedRecommendation(
            String recommendationId,
            String encounterId,
            String engine,
            List<BedCandidate> candidates,
            OffsetDateTime expiresAt,
            BigDecimal confidence,
            OffsetDateTime generatedAt
    ) {
    }

    public record BedAssignmentRequest(
            String bedId,
            String recommendationId,
            String assignmentType,
            String reason,
            Long version
    ) {
    }

    public record BedAssignment(
            String assignmentId,
            String encounterId,
            String bedId,
            String wardId,
            String roomId,
            String assignmentType,
            String status,
            String recommendationId,
            String approvalLevel,
            String secondaryApprovedBy,
            OffsetDateTime secondaryApprovedAt,
            String reason,
            String assignedBy,
            OffsetDateTime reservedAt,
            OffsetDateTime startedAt,
            OffsetDateTime endedAt
    ) {
    }

    public record ReasonRequest(String reason, Long version, String expectedStatus) {
    }

    public record TemporaryBedRequest(
            String roomId,
            String bedCode,
            String reason,
            String expectedReleaseDate,
            BigDecimal dailyFee
    ) {
    }
}
