package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubOutpatientPort implements OutpatientPort {

    static final String REGISTRATION_ID = "REG-10001";
    static final String PATIENT_ID = "P-10001";
    static final String NUMERIC_REGISTRATION_ID = "50001";
    static final String NUMERIC_PATIENT_ID = "10001";
    private static final LocalDate VISIT_DATE = LocalDate.of(2026, 12, 20);

    @Override
    public VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate) {
        if (NUMERIC_REGISTRATION_ID.equals(registrationId)) {
            if (NUMERIC_PATIENT_ID.equals(patientId)) {
                return new VisitValidity(true, NUMERIC_REGISTRATION_ID, NUMERIC_PATIENT_ID, "3001", "1001", VISIT_DATE, "SLOT-1", "VISITED");
            }
            return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
        }
        if ("50005".equals(registrationId)) {
            if ("10005".equals(patientId)) {
                return new VisitValidity(true, "50005", "10005", "3001", "1001", VISIT_DATE, "SLOT-1", "VISITED");
            }
            return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
        }
        if (!REGISTRATION_ID.equals(registrationId) || !PATIENT_ID.equals(patientId)) {
            return new VisitValidity(false, registrationId, patientId, null, null, visitDate, null, "MISMATCH");
        }
        return new VisitValidity(true, REGISTRATION_ID, PATIENT_ID, "DOC-01", "D01", VISIT_DATE, "SLOT-1", "VISITED");
    }

    @Override
    public RegistrationSummary getRegistrationSummary(String registrationId, String patientId) {
        RegistrationSummary summary = summaryOf(registrationId);
        if (summary == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在: " + registrationId);
        }
        if (patientId == null || patientId.isBlank()) {
            return summary;
        }
        if (!summary.patientId().equals(patientId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("挂号单与患者不匹配");
        }
        return summary;
    }

    private static RegistrationSummary summaryOf(String registrationId) {
        if (NUMERIC_REGISTRATION_ID.equals(registrationId)) {
            return new RegistrationSummary(
                    NUMERIC_REGISTRATION_ID, NUMERIC_PATIENT_ID, "3001", "1001", VISIT_DATE, "09:00", "09:15", "VISITED"
            );
        }
        if ("50005".equals(registrationId)) {
            return new RegistrationSummary(
                    "50005", "10005", "3001", "1001", VISIT_DATE, "09:00", "09:15", "VISITED"
            );
        }
        if ("50099".equals(registrationId)) {
            return new RegistrationSummary(
                    "50099", NUMERIC_PATIENT_ID, "3001", "1001", VISIT_DATE, "09:00", "09:15", "CANCELLED"
            );
        }
        if (REGISTRATION_ID.equals(registrationId)) {
            return new RegistrationSummary(
                    REGISTRATION_ID, PATIENT_ID, "DOC-01", "D01", VISIT_DATE, "09:00", "09:15", "VISITED"
            );
        }
        return null;
    }
}
