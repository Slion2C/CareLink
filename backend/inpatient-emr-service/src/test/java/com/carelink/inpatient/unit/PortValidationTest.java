package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PortValidationTest {

    @Test
    void billingConstantsRejectMissingOrNonPositiveAmount() {
        assertThat(BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT).isEqualTo("INPATIENT_SETTLEMENT");
        assertThat(BillingPort.REFUND_REASON_INPATIENT_CANCEL).isEqualTo("INPATIENT_CANCEL");

        assertThatThrownBy(() -> payment(null))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> payment(BigDecimal.ZERO))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> payment(new BigDecimal("-0.01")))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        BillingPort.PaymentCreateRequest created = payment(new BigDecimal("350.00"));
        assertThat(created.bizType()).isEqualTo(BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT);
        assertThat(created.amount()).isEqualByComparingTo("350.00");
    }

    @Test
    void aiSchemaVersionDefaultsToOneAndRoleIsUserOrAssistant() {
        AiPort.AiStructuredRequest defaulted = new AiPort.AiStructuredRequest(
                "req-1", AiPort.InpatientAiScene.EMR_GENERATION, null, null);
        AiPort.AiStructuredRequest blank = new AiPort.AiStructuredRequest(
                "req-2", AiPort.InpatientAiScene.EMR_CHAT, "  ", null);
        assertThat(defaulted.schemaVersion()).isEqualTo("1");
        assertThat(blank.schemaVersion()).isEqualTo("1");
        assertThatThrownBy(() -> new AiPort.AiStructuredRequest(
                "req-3", AiPort.InpatientAiScene.ORDER_REVIEW, "2", null))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        assertThat(new AiPort.AiMessage("user", "hello").role()).isEqualTo("user");
        assertThat(new AiPort.AiMessage("assistant", "ok").role()).isEqualTo("assistant");
        assertThatThrownBy(() -> new AiPort.AiMessage("system", "no"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void patientAccessContextValidatesInsideConstructor() {
        assertThatThrownBy(() -> new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, null, null))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_NURSING, null, " ", null))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        PatientPort.PatientAccessContext application = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null);
        assertThat(application.applicationId()).isNull();
        assertThat(application.registrationId()).isNull();

        PatientPort.PatientAccessContext record = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, "enc-1", null);
        record.validate();
        assertThat(record.encounterId()).isEqualTo("enc-1");

        assertThatThrownBy(() -> new PatientPort.PatientAccessContext("OUTPATIENT", null, "enc-1", null))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    private static BillingPort.PaymentCreateRequest payment(BigDecimal amount) {
        BigDecimal lineAmount = amount != null && amount.signum() > 0 ? amount : new BigDecimal("1.00");
        BillingPort.PaymentItem item = new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费", lineAmount, BigDecimal.ONE, lineAmount
        );
        return new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT,
                "SETTLE-1",
                "user-1",
                "patient-1",
                "住院结算",
                amount,
                List.of(item));
    }
}
