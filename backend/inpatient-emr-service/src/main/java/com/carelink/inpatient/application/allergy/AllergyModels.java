package com.carelink.inpatient.application.allergy;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * ALG-01～05 与 SH-EMR-01 的请求/响应对象。
 */
public final class AllergyModels {

    private AllergyModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AllergyCreateRequest(
            String allergyType,
            String allergenName,
            String reaction,
            String severity,
            String purpose,
            String encounterId,
            String registrationId,
            String applicationId
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AllergyReviewRequest(
            Integer version,
            String decision,
            String allergyId,
            String reason,
            String purpose,
            String encounterId,
            String registrationId,
            String applicationId
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AllergyUpdateRequest(
            Integer version,
            String allergyType,
            String allergenName,
            String reaction,
            String severity,
            String purpose,
            String encounterId,
            String registrationId,
            String applicationId
    ) {
    }

    public record AllergyItemView(
            String allergyId,
            String allergyType,
            String allergenName,
            String reaction,
            String severity,
            String sourceType,
            String status,
            String recordedBy,
            String reviewedBy,
            OffsetDateTime reviewedAt,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record AllergyProfileView(
            String patientId,
            String allergyStatus,
            int version,
            String reviewedBy,
            OffsetDateTime reviewedAt,
            OffsetDateTime updatedAt,
            List<AllergyItemView> items
    ) {
        public AllergyProfileView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record AllergyCreateView(
            String patientId,
            String allergyId,
            String status,
            String allergyStatus,
            int version
    ) {
    }

    public record AllergyReviewView(
            String patientId,
            String allergyStatus,
            int version,
            String allergyId,
            String status,
            OffsetDateTime reviewedAt
    ) {
    }

    public record AllergyEventView(
            String eventId,
            String patientId,
            String allergyId,
            int profileVersion,
            String action,
            String actorUserId,
            String actorName,
            String reason,
            JsonNode snapshot,
            OffsetDateTime createdAt
    ) {
    }

    public record InternalAllergyItem(
            String allergyId,
            String allergyType,
            String allergenName,
            String reaction,
            String severity,
            String sourceType,
            String status
    ) {
    }

    /** SH-EMR-01：version 为本地 allergy_profile 版本，供李组做过敏快照一致性校验。 */
    public record InternalAllergyView(
            String patientId,
            String allergyStatus,
            int version,
            List<InternalAllergyItem> items
    ) {
        public InternalAllergyView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
