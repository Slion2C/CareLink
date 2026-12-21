package com.carelink.inpatient.application.ai;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public final class AiModels {

    private AiModels() {
    }

    public record GenerateEmrRequest(
            String recordType,
            String templateCode,
            LocalDate recordDate,
            String instruction,
            String existingRecordId,
            List<String> additionalSourceIds
    ) {
    }

    public record GenerationTask(
            String generationId,
            String generationNo,
            String encounterId,
            String recordId,
            String recordType,
            String status,
            String progressStage,
            Integer progressPercent,
            String resultVersionId,
            Integer tokenIn,
            Integer tokenOut,
            Integer durationMs,
            String errorCode,
            String errorMessage,
            String modelName,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            OffsetDateTime createdAt,
            String consultationId,
            String emrCategory,
            String registrationId
    ) {
    }

    public record ParseIntentRequest(String utterance, String contextRecordId) {
    }

    public record IntentAction(
            String actionId,
            String type,
            String label,
            double confidence,
            boolean requiresConfirmation,
            List<String> evidence,
            Map<String, Object> parameters
    ) {
    }

    public record IntentResult(
            String intentId,
            String encounterId,
            String status,
            List<IntentAction> actions,
            OffsetDateTime expiresAt,
            OffsetDateTime createdAt
    ) {
    }

    public record ConfirmIntentRequest(List<String> selectedActionIds, JsonNode overrides) {
    }

    public record VersionedActionRequest(Long version, String comment) {
    }

    public record ReasonRequest(String reason, Long version, String expectedStatus) {
    }

    public record OrderPreReviewRequest(String orderId, String focus) {
    }

    public record AiRecommendation(
            String recommendationId,
            String encounterId,
            String applicationId,
            String orderId,
            String recommendationType,
            String status,
            String engine,
            String modelName,
            String promptVersion,
            JsonNode inputSummary,
            JsonNode candidates,
            JsonNode recommended,
            String explanation,
            BigDecimal confidence,
            OffsetDateTime expiresAt,
            String acceptedBy,
            OffsetDateTime acceptedAt,
            String acceptedResultId
    ) {
    }

    public record ToolDescriptor(
            String name,
            String description,
            String mode,
            boolean requiresConfirmation,
            Map<String, Object> inputSchema
    ) {
    }

    public record ToolExecuteRequest(String encounterId, Map<String, Object> args, String confirmationId) {
    }

    public record ToolExecutionResult(
            String toolName,
            String status,
            Object result,
            boolean requiresConfirmation,
            String confirmationId,
            String toolCallId,
            String message
    ) {
    }
}
