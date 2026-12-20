package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.DiagnosticPort;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * LIS/PACS 未接入。样例只声明来源，不表示检验已经通过。
 */
@Component
public class StubDiagnosticPort implements DiagnosticPort {

    public static final String SOURCE_LABEL = "PROTOTYPE_SAMPLE";

    @Override
    public List<LabResult> getLabResults(String encounterId) {
        requireEncounter(encounterId);
        return List.of(new LabResult(
                "LAB-SAMPLE-1",
                "样例检验项",
                null,
                null,
                OffsetDateTime.now(ZoneOffset.UTC),
                SOURCE_LABEL,
                false
        ));
    }

    @Override
    public List<ExamReport> getExamReports(String encounterId) {
        requireEncounter(encounterId);
        return List.of(new ExamReport(
                "EXAM-SAMPLE-1",
                "样例检查项",
                null,
                OffsetDateTime.now(ZoneOffset.UTC),
                SOURCE_LABEL,
                false
        ));
    }

    private static void requireEncounter(String encounterId) {
        if (encounterId == null || encounterId.isBlank()) {
            throw new DomainExceptions.ValidationException("检验检查查询缺少 encounterId");
        }
    }
}
