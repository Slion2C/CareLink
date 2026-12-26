package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.emr.EmrModels.EmrConflict;
import com.carelink.inpatient.application.emr.EmrModels.EmrEvidence;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.emr.EmrModels.EmrSection;
import com.carelink.inpatient.application.emr.EmrModels.EmrVersion;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrConflictEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrEvidenceEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

final class EmrViews {

    private EmrViews() {
    }

    static EmrRecord record(EmrRecordEntity entity, boolean qcRevisionNotice) {
        return new EmrRecord(
                EmrRules.text(entity.getId()),
                entity.getRecordNo(),
                entity.getEmrCategory(),
                EmrRules.text(entity.getEncounterId()),
                EmrRules.text(entity.getRegistrationId()),
                EmrRules.text(entity.getPatientId()),
                entity.getRecordType(),
                entity.getTitle(),
                entity.getRecordDate(),
                entity.getRecordSeq(),
                EmrRules.text(entity.getTemplateId()),
                entity.getTemplateVersion(),
                EmrRules.text(entity.getAuthorDoctorId()),
                EmrRules.text(entity.getDepartmentId()),
                entity.getStatus(),
                entity.getReviewStage(),
                entity.getDueRule(),
                utc(entity.getDueAt()),
                EmrRules.qcStatus(entity.getStatus(), entity.getDueAt(), LocalDateTime.now(java.time.ZoneOffset.UTC)),
                entity.getQcReturnReason(),
                qcRevisionNotice,
                EmrRules.text(entity.getCurrentVersionId()),
                entity.getCreationSource(),
                utc(entity.getSignedAt()),
                EmrRules.text(entity.getSignedBy()),
                utc(entity.getArchivedAt()),
                entity.getVersion(),
                utc(entity.getCreatedAt())
        );
    }

    static EmrVersion version(ObjectMapper mapper, EmrRecordVersionEntity entity) {
        return new EmrVersion(
                EmrRules.text(entity.getId()),
                EmrRules.text(entity.getRecordId()),
                entity.getVersionNo() == null ? 0 : entity.getVersionNo(),
                sections(mapper, entity.getContentJson()),
                entity.getContentHash(),
                entity.getSource(),
                entity.getChangeReason(),
                entity.getVersionStatus(),
                ConfigJson.read(mapper, entity.getDiffSegmentsJson()),
                EmrRules.text(entity.getAiGenerationId()),
                EmrRules.text(entity.getBasedOnVersionId()),
                EmrRules.text(entity.getCreatedBy()),
                utc(entity.getCreatedAt())
        );
    }

    static EmrConflict conflict(EmrConflictEntity entity) {
        return new EmrConflict(
                EmrRules.text(entity.getId()),
                EmrRules.text(entity.getRecordId()),
                EmrRules.text(entity.getVersionId()),
                entity.getSectionCode(),
                entity.getWrongText(),
                entity.getSourceLabel(),
                entity.getActualFact(),
                entity.getSuggestedFix(),
                EmrRules.resolved(entity.getResolved()),
                EmrRules.text(entity.getResolvedBy()),
                utc(entity.getResolvedAt()),
                utc(entity.getCreatedAt())
        );
    }

    static EmrEvidence evidence(EmrEvidenceEntity entity) {
        return new EmrEvidence(
                EmrRules.text(entity.getId()),
                EmrRules.text(entity.getVersionId()),
                entity.getSectionCode(),
                entity.getFieldCode(),
                entity.getSourceType(),
                EmrRules.text(entity.getSourceId()),
                entity.getSourceVersion(),
                entity.getExcerpt(),
                entity.getConfidence(),
                entity.getLocator(),
                entity.getRagDocVersion(),
                entity.getSupportStatus(),
                entity.getReviewStatus()
        );
    }

    private static List<EmrSection> sections(ObjectMapper mapper, String raw) {
        JsonNode root = ConfigJson.read(mapper, raw);
        JsonNode array = root == null ? null : root.get("sections");
        List<EmrSection> sections = new ArrayList<>();
        if (array == null || !array.isArray()) {
            return List.of();
        }
        for (JsonNode node : array) {
            JsonNode fields = node.get("fields");
            JsonNode confidence = node.get("confidence");
            sections.add(new EmrSection(
                    node.path("code").asText(""),
                    node.path("title").asText(""),
                    node.path("content").asText(""),
                    fields == null || fields.isNull() ? mapper.createObjectNode() : fields,
                    confidence == null || !confidence.isNumber() ? null : confidence.decimalValue(),
                    evidenceIds(node.get("evidenceIds"))
            ));
        }
        return List.copyOf(sections);
    }

    private static List<String> evidenceIds(JsonNode evidence) {
        if (evidence == null || !evidence.isArray()) {
            return null;
        }
        List<String> ids = new ArrayList<>();
        evidence.forEach(item -> ids.add(item.asText()));
        return List.copyOf(ids);
    }

    private static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }
}
