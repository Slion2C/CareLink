package com.carelink.inpatient.application.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * I-01～I-15 与 C-01/C-02 的请求和响应。对外 ID 一律字符串。
 */
public final class ConfigModels {

    private ConfigModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoomTypeCommand(
            String typeCode,
            String typeName,
            Integer bedCount,
            BigDecimal dailyFee,
            String description,
            String status,
            Integer sortNo
    ) {
    }

    public record RoomTypeView(
            String roomTypeId,
            String typeCode,
            String typeName,
            int bedCount,
            BigDecimal dailyFee,
            String description,
            String status,
            int sortNo
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CareLevelCommand(
            String levelCode,
            String levelName,
            Integer levelOrder,
            BigDecimal dailyFee,
            String description,
            String status,
            Integer sortNo
    ) {
    }

    public record CareLevelView(
            String careLevelId,
            String levelCode,
            String levelName,
            int levelOrder,
            BigDecimal dailyFee,
            String description,
            String status,
            int sortNo
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EmrTemplateCommand(
            String code,
            String recordType,
            String name,
            String templateVersion,
            JsonNode sectionSchema,
            String promptCode,
            JsonNode defaultContent,
            String status,
            LocalDate effectiveFrom,
            String description
    ) {
    }

    public record EmrTemplateView(
            String templateId,
            String code,
            String recordType,
            String name,
            String templateVersion,
            JsonNode sectionSchema,
            String promptCode,
            JsonNode defaultContent,
            String status,
            LocalDate effectiveFrom,
            String description,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PathwayItemCommand(
            String category,
            String title,
            String description,
            Integer offsetHours,
            Integer dueOffsetHours,
            Boolean required,
            JsonNode condition,
            JsonNode action,
            Integer sortNo
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ClinicalPathwayCommand(
            String code,
            String name,
            String departmentId,
            String diagnosisCode,
            String diagnosisName,
            String pathwayVersion,
            String status,
            String description,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            List<PathwayItemCommand> items
    ) {
    }

    public record PathwayItemView(
            String itemId,
            String category,
            String title,
            String description,
            int offsetHours,
            Integer dueOffsetHours,
            boolean required,
            JsonNode condition,
            JsonNode action,
            int sortNo
    ) {
    }

    public record ClinicalPathwayView(
            String pathwayId,
            String code,
            String name,
            String departmentId,
            String diagnosisCode,
            String diagnosisName,
            String pathwayVersion,
            String status,
            String description,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            List<PathwayItemView> items
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WardCommand(
            String wardCode,
            String wardName,
            String departmentId,
            String location,
            String genderPolicy,
            Boolean isolationSupported,
            String status,
            Integer sortNo
    ) {
    }

    public record WardView(
            String wardId,
            String wardCode,
            String wardName,
            String departmentId,
            String location,
            String genderPolicy,
            boolean isolationSupported,
            String status,
            // 展示名称（沈组本地增量字段，查不到为 null，前端以编号副行兜底）
            String departmentName
    ) {
        /** 兼容旧构造：无科室名称。 */
        public WardView(
                String wardId, String wardCode, String wardName, String departmentId,
                String location, String genderPolicy, boolean isolationSupported, String status
        ) {
            this(wardId, wardCode, wardName, departmentId, location, genderPolicy,
                    isolationSupported, status, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BedLayoutCommand(String bedCode, String bedType, String status) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoomLayoutCommand(
            String roomNo,
            String roomTypeId,
            String floorNo,
            String genderRestriction,
            String isolationLevel,
            List<BedLayoutCommand> beds
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WardLayoutCommand(List<RoomLayoutCommand> rooms) {
    }

    public record BedLayoutView(String bedCode, String bedType, String status) {
    }

    public record RoomLayoutView(
            String roomNo,
            String roomTypeId,
            String floorNo,
            String genderRestriction,
            String isolationLevel,
            List<BedLayoutView> beds
    ) {
    }

    public record WardLayoutView(
            String wardId,
            String wardName,
            List<RoomLayoutView> rooms,
            OffsetDateTime updatedAt
    ) {
    }

    public record BedView(
            String bedId,
            String wardId,
            String roomId,
            String roomNo,
            String bedCode,
            String bedType,
            String status,
            boolean isAddedBed,
            boolean isLocked,
            String lockReason,
            String currentEncounterId,
            OffsetDateTime cleaningUntil,
            OffsetDateTime archivedAt,
            BigDecimal dailyFee,
            String unavailableReason
    ) {
    }
}
