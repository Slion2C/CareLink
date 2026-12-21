package com.carelink.inpatient.application.discharge;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

public final class DischargeModels {

    private DischargeModels() {
    }

    public record InitiateDischargeRequest(LocalDate plannedDischargeDate, String reason) {
    }

    public record CompleteDischargeRequest(String settlementNo, String note) {
    }

    public record CancelDischargeRequest(String reason, Integer version) {
    }

    public record GenerateChargeRequest(LocalDate fromDate, LocalDate toDate, Boolean forceRecalculate) {
    }

    public record SubmitChargeRequest(List<String> chargeIds, String payerUserId) {
    }

    public record AdjustChargeRequest(
            BigDecimal quantity,
            BigDecimal unitPrice,
            BigDecimal amount,
            String reason,
            Integer version
    ) {
    }

    public record VoidChargeRequest(String reason, Integer version) {
    }

    public record DischargeProcess(
            String dischargeId,
            String dischargeNo,
            String encounterId,
            String status,
            LocalDate plannedDischargeDate,
            String initiatedBy,
            OffsetDateTime initiatedAt,
            String dischargeSummaryRecordId,
            String settlementNo,
            String payOrderNo,
            String payerUserId,
            BigDecimal settlementAmount,
            String settlementStatus,
            OffsetDateTime completedAt,
            String cancelReason,
            String dischargeType,
            boolean debtWarning,
            String drgHint,
            String followUpOwner,
            String followUpPhone,
            String consentDocRef,
            Integer version
    ) {
    }

    public record ChargeItem(
            String chargeId,
            String encounterId,
            String chargeKey,
            String sourceType,
            String sourceId,
            String itemCode,
            String itemName,
            BigDecimal quantity,
            String unit,
            BigDecimal unitPrice,
            BigDecimal amount,
            LocalDate chargeDate,
            String status,
            String settlementNo,
            String payOrderNo,
            String voidReason,
            boolean selfPayFlag,
            boolean reimbursableFlag,
            Integer version
    ) {
    }

    public record ChargeGenerateResult(
            String encounterId,
            int generatedCount,
            @JsonSerialize(using = WholeNumberSerializer.class) BigDecimal totalAmount,
            List<ChargeItem> items,
            OffsetDateTime generatedAt
    ) {
    }

    public record ChargeSubmitResult(
            String encounterId,
            String batchNo,
            int submittedCount,
            @JsonSerialize(using = WholeNumberSerializer.class) BigDecimal totalAmount,
            String status,
            OffsetDateTime submittedAt,
            String payOrderNo,
            String bizOrderNo
    ) {
    }

    /**
     * 整数金额按 JSON 整数写出，零费用的 0 才能通过契约里的整数断言。
     */
    public static final class WholeNumberSerializer extends JsonSerializer<BigDecimal> {
        @Override
        public void serialize(BigDecimal value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            if (value == null) {
                gen.writeNull();
                return;
            }
            BigDecimal plain = value.stripTrailingZeros();
            if (plain.scale() <= 0) {
                gen.writeNumber(plain.longValue());
            } else {
                gen.writeNumber(value);
            }
        }
    }

    public record AccountSummary(
            String encounterId,
            String inpatientNo,
            BigDecimal occurredAmount,
            BigDecimal settledAmount,
            BigDecimal outstandingAmount,
            String settlementStatus,
            String payOrderNo,
            String payStatus,
            String source,
            OffsetDateTime lastSyncedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal prepaidAmount
    ) {
    }
}
