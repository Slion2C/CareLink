package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointPatientAdapter implements PatientPort {

    private final CommonInternalFeignClient common;

    public JointPatientAdapter(CommonInternalFeignClient common) {
        this.common = common;
    }

    @Override
    public PatientBasic getPatientBasic(String patientId, PatientAccessContext access) {
        access.validate();
        RemoteEnvelope<PatientBasic> envelope = common.getPatientBasic(
                patientId, access.purpose(), access.applicationId(), access.encounterId(), access.registrationId()
        );
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public AccessCheckResult verifyAccess(String patientId, PatientAccessContext access) {
        access.validate();
        RemoteEnvelope<AccessCheckResult> envelope = common.verifyAccess(new CommonInternalFeignClient.PatientAccessRequest(
                patientId, access.purpose(), access.applicationId(), access.encounterId(), access.registrationId()
        ));
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public List<PatientBasic> batchGetBasic(String purpose, List<PatientBatchItem> items) {
        RemoteEnvelope<CommonInternalFeignClient.PatientBatchData> envelope =
                common.batchPatients(new CommonInternalFeignClient.PatientBatchRequest(purpose, items));
        CommonInternalFeignClient.PatientBatchData data =
                JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        return data.items() == null ? List.of() : List.copyOf(data.items());
    }

    @Override
    public AllergyProfile getAllergies(String patientId, PatientAccessContext access) {
        access.validate();
        RemoteEnvelope<AllergyProfile> envelope = common.getAllergies(
                patientId, access.purpose(), access.applicationId(), access.encounterId(), access.registrationId()
        );
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }
}
