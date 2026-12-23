package com.carelink.inpatient.infrastructure.integration.port;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

/**
 * 李组检查/检验与 AI 诊断防腐层，对接 /internal/li/v1 的 8 个接口：
 * LI-CAT-01/02、LI-EXAM-01～05、LI-AI-01。
 */
public interface LiExamPort {

    PortPage<MedicalTechItem> listMedicalTechnologies(
            String techType,
            String keyword,
            Boolean enabled,
            Integer page,
            Integer size
    );

    MedicalTechItem getMedicalTechnology(String medicalTechnologyId);

    ExamExecutionPushResult pushExamExecution(ExamExecutionPushRequest request, String idempotencyKey);

    ExamExecutionCancelResult cancelExamExecution(String examOrderId, String reason, String idempotencyKey);

    List<LiExamReport> listExamReports(String registrationId);

    List<LiLabResult> listLisResults(String registrationId);

    LiExamRequestResult getExamRequestResult(String examRequestId);

    LiDiagnosisAdvice getDiagnosisAdvice(String examOrderId);

    record PortPage<T>(List<T> items, int page, int size, long total) {
        public PortPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    record MedicalTechItem(
            String medicalTechnologyId,
            String techName,
            String techType,
            BigDecimal techPrice,
            String requiredEquipType,
            String departmentId,
            boolean enabled,
            Boolean orderable,
            String unavailableReason
    ) {
        /** 旧 7 参兼容：未显式提供 orderable 时按 enabled 回退，停用项统一标记 DISABLED。 */
        public MedicalTechItem(
                String medicalTechnologyId,
                String techName,
                String techType,
                BigDecimal techPrice,
                String requiredEquipType,
                String departmentId,
                boolean enabled
        ) {
            this(
                    medicalTechnologyId,
                    techName,
                    techType,
                    techPrice,
                    requiredEquipType,
                    departmentId,
                    enabled,
                    enabled,
                    enabled ? null : "DISABLED"
            );
        }

        public boolean isOrderable() {
            if (!enabled) {
                return false;
            }
            if (orderable != null) {
                return orderable;
            }
            if (unavailableReason != null && !unavailableReason.isBlank()) {
                return false;
            }
            return true;
        }

        public String effectiveUnavailableReason() {
            if (!enabled) {
                return "DISABLED";
            }
            if (isOrderable()) {
                return null;
            }
            if (unavailableReason == null || unavailableReason.isBlank()) {
                return "UNAVAILABLE";
            }
            return unavailableReason.trim().toUpperCase(Locale.ROOT);
        }
    }

    record ExamExecutionItem(
            String examRequestId,
            String medicalTechnologyId,
            String examType,
            String requestInfo,
            String itemName,
            BigDecimal itemPrice,
            BigDecimal quantity
    ) {
    }

    record ExamExecutionPushRequest(
            String examOrderId,
            String examOrderNo,
            String registrationId,
            String patientId,
            String doctorId,
            String payOrderNo,
            String payStatus,
            List<ExamExecutionItem> items
    ) {
    }

    record ExamExecutionPushResult(String examOrderId, List<String> acceptedRequestIds) {
        public ExamExecutionPushResult {
            acceptedRequestIds = acceptedRequestIds == null ? List.of() : List.copyOf(acceptedRequestIds);
        }
    }

    record ExamExecutionCancelRequest(String reason) {
    }

    record ExamExecutionCancelResult(String examOrderId, boolean cancelled, String message) {
    }

    record LiExamReport(
            String examRequestId,
            String examOrderId,
            String registrationId,
            String itemName,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime
    ) {
    }

    record LiLabResult(
            String examRequestId,
            String examOrderId,
            String registrationId,
            String itemName,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime
    ) {
    }

    record LiExamRequestResult(
            String examRequestId,
            String examOrderId,
            String examType,
            String examState,
            String examResult,
            String resultFileId,
            OffsetDateTime finishTime,
            boolean pending
    ) {
    }

    record LiDiagnosisAdvice(
            String adviceId,
            String examOrderId,
            String diagnosisAdvice,
            String evidence,
            String allergyStatus,
            String status
    ) {
    }
}
