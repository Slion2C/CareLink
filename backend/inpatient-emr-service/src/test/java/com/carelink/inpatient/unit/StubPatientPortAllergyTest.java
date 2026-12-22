package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPatientPort;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StubPatientPortAllergyTest {

    private final StubPatientPort port = new StubPatientPort();
    private final PatientPort.PatientAccessContext access = new PatientPort.PatientAccessContext(
            PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null
    );

    @Test
    void unknownAndNullPatientsAreNotReportedAsNoAllergy() {
        assertThat(port.getAllergies("P-UNKNOWN", access).allergyStatus()).isEqualTo("UNKNOWN");
        assertThat(port.getAllergies("P-10001", access).allergyStatus()).isEqualTo("NONE_KNOWN");

        assertThatThrownBy(() -> port.getAllergies("P-NO-SUCH", access))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThatThrownBy(() -> port.getAllergies(null, access))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.getAllergies("  ", access))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.getAllergies("P-FORBIDDEN", access))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> port.getAllergies("P-FAIL", access))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
    }

    @Test
    void numericForbiddenPatientIsDeniedByVerifyAccess() {
        assertThatThrownBy(() -> port.verifyAccess("10003", access))
                .isInstanceOfSatisfying(DomainExceptions.AccessDeniedForResourceException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        assertThat(port.verifyAccess("10001", access).allowed()).isTrue();
    }

    @Test
    void verifySelfValidatesPositivePatientIdAndFailsClosed() {
        assertThat(port.verifySelf("10001", "10001").isSelf()).isTrue();
        assertThat(port.verifySelf("10001", "10002").isSelf()).isFalse();
        assertThat(port.verifySelf("10003", "10003").isSelf()).isFalse();
        assertThat(port.verifySelf("P-FORBIDDEN", "10003").isSelf()).isFalse();
        assertThatThrownBy(() -> port.verifySelf("10004", "10004"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThatThrownBy(() -> port.verifySelf("P-FAIL", "P-FAIL"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThatThrownBy(() -> port.verifySelf("abc", "abc"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.verifySelf("0", "0"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> port.verifySelf("-1", "-1"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }
}
