package com.carelink.inpatient.application.exam;

import jakarta.validation.constraints.DecimalMax;

import jakarta.validation.Valid;

import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 门诊检查检验全闭环（SH-EXAM-01～06 / SH-CHK-01～02）请求与视图模型。
 */
public final class ExamModels {

    private ExamModels() {
    }

    public record ExamOrderCreateRequest(
            @Size(max = 1000, message = "临床诊断不能超过1000字") String clinicalDiagnosis,
            @Valid @Size(max = 50, message = "检查明细不能超过50条") List<ExamItemCreate> items,
            // 可选患者提示：本地无记录/明日单时用于查余组摘要，须与摘要患者一致且挂号属本人
            String patientId
    ) {
    }

    public record ExamItemCreate(
            String medicalTechnologyId,
            String examType,
            String requestInfo,
            @DecimalMax(value = "1000", message = "数量超出上限") BigDecimal quantity
    ) {
    }

    public record ExamSubmitRequest(
            Integer version,
            String payerUserId
    ) {
    }

    public record ExamCancelRequest(
            Integer version,
            String reason
    ) {
    }

    public record ExamExecutionRequest(
            String examState,
            String equipmentId,
            String assignReason,
            String examResult,
            String resultFileId,
            String finishTime,
            String executorDoctorId
    ) {
    }

    public record ExamOrderView(
            String examOrderId,
            String examOrderNo,
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            @Size(max = 1000, message = "临床诊断不能超过1000字") String clinicalDiagnosis,
            String payOrderNo,
            String payStatus,
            String payerUserId,
            BigDecimal totalAmount,
            Integer itemCount,
            Boolean allDone,
            String adviceStatus,
            String cancelState,
            Integer version,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            List<ExamRequestView> items,
            String adviceId,
            String diagnosisAdvice,
            String adviceEvidence,
            String adviceAllergyStatus
    ) {
        public ExamOrderView {
            items = items == null ? List.of() : List.copyOf(items);
        }

        public ExamOrderView(
                String examOrderId,
                String examOrderNo,
                String registrationId,
                String patientId,
                String doctorId,
                String departmentId,
                String clinicalDiagnosis,
                String payOrderNo,
                String payStatus,
                String payerUserId,
                BigDecimal totalAmount,
                Integer itemCount,
                Boolean allDone,
                String adviceStatus,
                String cancelState,
                Integer version,
                OffsetDateTime createdAt,
                OffsetDateTime updatedAt,
                List<ExamRequestView> items
        ) {
            this(
                    examOrderId, examOrderNo, registrationId, patientId, doctorId, departmentId,
                    clinicalDiagnosis, payOrderNo, payStatus, payerUserId, totalAmount, itemCount,
                    allDone, adviceStatus, cancelState, version, createdAt, updatedAt, items,
                    null, null, null, null
            );
        }
    }

    public record ExamRequestView(
            String examRequestId,
            String medicalTechnologyId,
            String examType,
            String requestInfo,
            String itemName,
            BigDecimal itemPrice,
            @DecimalMax(value = "1000", message = "数量超出上限") BigDecimal quantity,
            String examState,
            String checkInStatus,
            String equipmentId,
            String assignReason,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime,
            String executorDoctorId
    ) {
    }

    public record ExamCheckInView(
            String examRequestId,
            String registrationId,
            String checkInStatus,
            OffsetDateTime checkedInAt,
            String payStatus,
            String examState
    ) {
    }

    public record ExamCatalogItemView(
            String medicalTechnologyId,
            String techName,
            String techType,
            BigDecimal techPrice,
            String requiredEquipType,
            String departmentId,
            boolean enabled,
            boolean orderable,
            String unavailableReason
    ) {
    }

    public record ExamCatalogPageView(
            List<ExamCatalogItemView> items,
            int page,
            int size,
            long total
    ) {
        public ExamCatalogPageView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
