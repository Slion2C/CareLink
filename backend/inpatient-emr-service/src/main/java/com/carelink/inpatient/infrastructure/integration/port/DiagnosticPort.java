package com.carelink.inpatient.infrastructure.integration.port;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * LIS/PACS 防腐层。未接入真实服务时必须标明来源，不得伪造“检验通过”。
 */
public interface DiagnosticPort {

    List<LabResult> getLabResults(String encounterId);

    List<ExamReport> getExamReports(String encounterId);

    record LabResult(
            String resultId,
            String itemName,
            String valueText,
            String unit,
            OffsetDateTime reportedAt,
            String sourceLabel,
            boolean verified
    ) {
    }

    record ExamReport(
            String reportId,
            String itemName,
            String conclusion,
            OffsetDateTime reportedAt,
            String sourceLabel,
            boolean verified
    ) {
    }
}
