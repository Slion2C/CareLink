package com.carelink.inpatient.application.nursing;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * 护理任务与工作量接口对象。外部 ID 用字符串，version 保持整数。
 */
public final class NursingModels {

    private NursingModels() {
    }

    public record TaskAssignRequest(String nurseId, String shiftCode, String comment, Long version) {
    }

    public record TaskCompleteRequest(String status, JsonNode result, String note, Long version) {
    }

    public record ExecutionTask(
            String taskId,
            String planId,
            String encounterId,
            String wardId,
            String taskType,
            String title,
            String description,
            String assignedNurseId,
            String assignedNurseName,
            String shiftCode,
            OffsetDateTime plannedAt,
            String status,
            Boolean highRisk,
            String doubleCheckBy,
            OffsetDateTime doubleCheckAt,
            BigDecimal points,
            OffsetDateTime startedAt,
            OffsetDateTime executedAt,
            String executionNote,
            JsonNode result,
            String skipReason,
            Integer version
    ) {
    }

    public record NurseWorkload(
            String wardId,
            String nurseId,
            String nurseName,
            LocalDate statDate,
            String shiftCode,
            Integer taskTotal,
            Integer taskCompleted,
            Integer taskSkipped,
            Integer taskPending,
            BigDecimal workloadPoints,
            OffsetDateTime generatedAt
    ) {
    }
}
