package com.carelink.inpatient.application.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 模块 I 高级配置 I-16～I-26 的请求与响应对象，逐字段对齐 06 住院接口对象。
 * RagKnowledgeDoc 请求/响应严禁包含 storageUri，仅暴露受控 fileId。
 */
public final class AdvancedConfigModels {

    private AdvancedConfigModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WardFloorLayoutRequest(JsonNode layout, Boolean active) {
    }

    public record WardFloorLayoutView(
            String layoutId,
            String wardId,
            String floorCode,
            int layoutVersion,
            JsonNode layout,
            boolean active,
            String updatedBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record NurseZoneRoomView(String roomId, String roomNo) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NurseZoneRequest(
            String zoneCode,
            String zoneName,
            String primaryNurseId,
            Boolean allowSoloHighRisk,
            String status,
            List<String> roomIds
    ) {
    }

    public record NurseZoneView(
            String zoneId,
            String wardId,
            String zoneCode,
            String zoneName,
            String primaryNurseId,
            String primaryNurseName,
            boolean allowSoloHighRisk,
            String status,
            List<NurseZoneRoomView> rooms,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RagKnowledgeDocRequest(
            String docCode,
            String docTitle,
            String sourceType,
            String version,
            String abstractText,
            String departmentScope,
            List<String> icdCodes,
            List<String> riskTags,
            BigDecimal authorityScore,
            String ownerDept,
            String fileId,
            String chromaCollection,
            String status
    ) {
    }

    public record RagKnowledgeDocView(
            String docId,
            String docCode,
            String docTitle,
            String sourceType,
            String version,
            String abstractText,
            String departmentScope,
            List<String> icdCodes,
            List<String> riskTags,
            BigDecimal authorityScore,
            String ownerDept,
            String fileId,
            String chromaCollection,
            int chunkCount,
            String status,
            String uploadedBy,
            String maintainedBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RagSkillRequest(
            String skillCode,
            String skillName,
            String abstractText,
            List<String> triggerKeywords,
            JsonNode ragScope,
            Integer topK,
            BigDecimal minScore,
            String status
    ) {
    }

    public record RagSkillView(
            String skillId,
            String skillCode,
            String skillName,
            String abstractText,
            List<String> triggerKeywords,
            JsonNode ragScope,
            Integer topK,
            BigDecimal minScore,
            String status,
            String maintainedBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }
}
