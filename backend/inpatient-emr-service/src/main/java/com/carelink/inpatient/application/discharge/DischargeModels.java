package com.carelink.inpatient.application.discharge;

import jakarta.validation.constraints.DecimalMax;

import jakarta.validation.constraints.Size;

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

    /**
     * D-08 出院类型入参：dischargeType 缺省 IMPROVED；PENDING_LAB 须随访责任人+电话，
     * AGAINST_ADVICE 须告知书签字引用，DEATH/TRANSFER/AGAINST_ADVICE 须填写原因（reason）。
     */
    public record InitiateDischargeRequest(
            LocalDate plannedDischargeDate,
            String reason,
            String dischargeType,
            String followUpOwner,
            String followUpPhone,
            String consentDocRef
    ) {
        /** 兼容旧构造：好转出院、无随访/告知书字段。 */
        public InitiateDischargeRequest(LocalDate plannedDischargeDate, String reason) {
            this(plannedDischargeDate, reason, null, null, null, null);
        }
    }

    public record CompleteDischargeRequest(String settlementNo, String note) {
    }

    public record CancelDischargeRequest(String reason, Integer version) {
    }

    public record GenerateChargeRequest(LocalDate fromDate, LocalDate toDate, Boolean forceRecalculate) {
    }

    public record SubmitChargeRequest(@Size(max = 500, message = "费用明细不能超过500条") List<String> chargeIds, String payerUserId) {
    }

    public record AdjustChargeRequest(
            @DecimalMax(value = "100000", message = "数量超出上限") BigDecimal quantity,
            @DecimalMax(value = "10000000", message = "单价超出上限") BigDecimal unitPrice,
            @DecimalMax(value = "100000000", message = "金额超出上限") BigDecimal amount,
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
            Integer version,
            // Phase 3 费用目录与医保拆分（追加字段，旧字段顺序不变）。
            // category 见 ChargeCatalog.Category；医保待确认时拆分金额为 null、
            // splitStatus=PENDING_INSURANCE，不默认自费。
            String category,
            String categoryLabel,
            BigDecimal selfPayAmount,
            BigDecimal reimbursableAmount,
            String insuranceType,
            String splitStatus,
            String splitRuleSource
    ) {
    }

    /** 账户按目录分类汇总；selfPay/reimbursable 为已确认拆分之和，待确认 = amount − 两者。 */
    public record CategorySummary(
            String category,
            String categoryLabel,
            BigDecimal amount,
            BigDecimal selfPayAmount,
            BigDecimal reimbursableAmount,
            int count
    ) {
    }

    /** 账户按费用日期汇总；口径同 CategorySummary。 */
    public record DailySummary(
            LocalDate chargeDate,
            BigDecimal amount,
            BigDecimal selfPayAmount,
            BigDecimal reimbursableAmount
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
            @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal prepaidAmount,
            // Phase 3 医保拆分汇总（追加字段）：occurred = selfPay + reimbursable + pendingSplit，
            // 只计非 VOID 行；存量拆分列为空的行按当前规则即时补算。
            String insuranceType,
            BigDecimal selfPayAmount,
            BigDecimal reimbursableAmount,
            BigDecimal pendingSplitAmount,
            List<CategorySummary> categories,
            List<DailySummary> daily
    ) {
    }
}
