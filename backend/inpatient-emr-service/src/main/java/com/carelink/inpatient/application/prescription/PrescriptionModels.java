package com.carelink.inpatient.application.prescription;

import jakarta.validation.constraints.DecimalMax;

import jakarta.validation.Valid;

import jakarta.validation.constraints.Size;

import com.carelink.inpatient.application.port.LiDrugPort.InteractionWarning;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Wave 7C-2 门诊处方、药房签到与李组回写模型（SH-RX-01~07 / SH-CHK-03~04）。
 */
public final class PrescriptionModels {

    private PrescriptionModels() {
    }

    public record CreatePrescriptionRequest(
            @Size(max = 1000, message = "诊断不能超过1000字") String diagnosis,
            String examOrderId,
            String previousPrescriptionNo,
            @Valid @Size(max = 100, message = "处方明细不能超过100条") List<CreatePrescriptionItem> items,
            // 可选患者提示：本地无记录/明日单时用于查余组摘要，须与摘要患者一致且挂号属本人
            String patientId
    ) {
    }

    public record CreatePrescriptionItem(
            String drugId,
            String drugUsage,
            @DecimalMax(value = "100000", message = "药品数量超出上限") BigDecimal drugNumber
    ) {
    }

    public record CancelPrescriptionRequest(
            Long version,
            String reason
    ) {
    }

    public record PharmacyStatusRequest(
            String pharmacyStatus,
            String payOrderNo,
            String payStatus,
            String payerUserId,
            String refundNo,
            JsonNode shortages,
            String checkInTime,
            String callTime,
            String reviewResult,
            String reviewRemark,
            String returnReason,
            String pharmacistId,
            String dispensedAt
    ) {
    }

    public record PrescriptionItemView(
            String prescriptionItemId,
            String drugId,
            String drugName,
            String drugUsage,
            @DecimalMax(value = "100000", message = "药品数量超出上限") BigDecimal drugNumber,
            BigDecimal drugPrice,
            BigDecimal amount
    ) {
    }

    public record PrescriptionView(
            String prescriptionId,
            String prescriptionNo,
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            @Size(max = 1000, message = "诊断不能超过1000字") String diagnosis,
            String examOrderId,
            String previousPrescriptionNo,
            String pharmacyStatus,
            String payOrderNo,
            String payStatus,
            String payerUserId,
            String refundNo,
            JsonNode shortages,
            OffsetDateTime checkInTime,
            OffsetDateTime callTime,
            OffsetDateTime arriveTime,
            String reviewResult,
            String reviewRemark,
            String returnReason,
            String pharmacistId,
            OffsetDateTime dispensedAt,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            Integer version,
            BigDecimal totalAmount,
            boolean interactionUnchecked,
            List<InteractionWarning> interactionWarnings,
            String assistantMessage,
            List<PrescriptionItemView> items
    ) {
        public PrescriptionView {
            interactionWarnings = interactionWarnings == null ? List.of() : List.copyOf(interactionWarnings);
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record PharmacyCheckInView(
            String prescriptionId,
            String prescriptionNo,
            String registrationId,
            String patientId,
            String checkInStatus,
            OffsetDateTime checkedInAt,
            String pharmacyStatus
    ) {
    }

    /** 药房待入队列表项：单张签到视图的超集，供李组药房队列发现待处理处方。 */
    public record PharmacyCheckInListItemView(
            String prescriptionId,
            String prescriptionNo,
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            String checkInStatus,
            OffsetDateTime checkedInAt,
            String pharmacyStatus,
            String payStatus,
            OffsetDateTime createdAt
    ) {
    }

    public record ArchivePrescriptionEmrView(
            String prescriptionId,
            String registrationId,
            String recordId,
            String versionId,
            String archiveId,
            String archiveNo,
            String fileId,
            String status,
            OffsetDateTime archivedAt
    ) {
    }

    /** 保存前审核建议（李组返回 + 沈组拼好的展示文案）；不是药师审方结论。 */
    public record PrescriptionAdviceView(
            String adviceId,
            String aiSuggestion,
            String aiRemark,
            List<String> warnings,
            String allergyStatus,
            Boolean allergyFetched,
            Boolean interactionUnchecked,
            Boolean stockEnough,
            String assistantMessage
    ) {
        public PrescriptionAdviceView {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    public record DrugCatalogItemView(
            String drugId,
            String drugName,
            String drugFormat,
            BigDecimal drugPrice,
            BigDecimal stockQuantity,
            String substituteGroup,
            boolean enabled
    ) {
    }
}
