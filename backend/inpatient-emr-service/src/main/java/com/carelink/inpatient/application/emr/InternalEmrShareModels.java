package com.carelink.inpatient.application.emr;

import java.time.LocalDate;

/**
 * 对李组内部共享（SH-EMR-02 / SH-EMR-03）的严格脱敏视图，仅暴露临床必要字段。
 */
public final class InternalEmrShareModels {

    private InternalEmrShareModels() {
    }

    public record OutpatientEmrSummaryView(
            String registrationId,
            String patientId,
            String doctorId,
            String chiefComplaint,
            String presentIllness,
            String physicalExam,
            String initialDiagnosis,
            String recordStatus
    ) {
    }

    /**
     * SH-EMR-03 历史病历项。diagnosisSummary/medicationSummary 为三组 07 文档字段名的
     * 向后兼容别名（分别映射 initialDiagnosis 与用药/处理计划摘要，无用药段时回退 summary），
     * 既有字段全部保留，李组可按任一命名取值。
     */
    public record PatientEmrHistoryItem(
            String recordId,
            String emrCategory,
            String recordType,
            LocalDate recordDate,
            String title,
            String initialDiagnosis,
            String summary,
            String diagnosisSummary,
            String medicationSummary,
            String status,
            boolean qcRevisionNotice
    ) {
    }
}
