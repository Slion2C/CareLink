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

    public record PatientEmrHistoryItem(
            String recordId,
            String emrCategory,
            String recordType,
            LocalDate recordDate,
            String title,
            String initialDiagnosis,
            String summary,
            String status,
            boolean qcRevisionNotice
    ) {
    }
}
