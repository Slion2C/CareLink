package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointOutpatientAdapter implements OutpatientPort {

    private final RegistrationInternalFeignClient registration;

    public JointOutpatientAdapter(RegistrationInternalFeignClient registration) {
        this.registration = registration;
    }

    @Override
    public VisitValidity isVisitValid(String registrationId, String patientId, LocalDate visitDate) {
        RemoteEnvelope<VisitValidity> envelope = registration.visitValid(registrationId, patientId, visitDate);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public RegistrationSummary getRegistrationSummary(String registrationId, String patientId) {
        RemoteEnvelope<RegistrationSummary> envelope = registration.summary(registrationId, patientId);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }
}
