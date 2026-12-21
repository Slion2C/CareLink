package com.carelink.inpatient.application.discharge;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DischargeRulesTest {

    @Test
    void chargeKeysStayStableForTheSameEncounterAndBusinessDate() {
        LocalDate day = LocalDate.of(2026, 12, 21);
        assertThat(DischargeRules.bedChargeKey(50L, day)).isEqualTo("BED:50:2026-12-21");
        assertThat(DischargeRules.careChargeKey(50L, day)).isEqualTo("CARE:50:2026-12-21");
    }

    @Test
    void dateRangeRejectsAnEmptyOrReversedWindow() {
        assertThatThrownBy(() -> DischargeRules.requireDateRange(null, LocalDate.of(2026, 12, 21)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> DischargeRules.requireDateRange(LocalDate.of(2026, 12, 22), LocalDate.of(2026, 12, 21)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void adjustRequiresAmountToMatchRoundedUnitTimesQuantity() {
        DischargeRules.requireAdjustable(new BigDecimal("1.500"), new BigDecimal("100.00"), new BigDecimal("150.00"));
        assertThatThrownBy(() -> DischargeRules.requireAdjustable(
                new BigDecimal("1.500"), new BigDecimal("100.00"), new BigDecimal("999.00")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> DischargeRules.requireAdjustable(
                new BigDecimal("1.0000"), new BigDecimal("10.00"), new BigDecimal("10.00")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void payerCannotBeTheCurrentLoginAndMustBeNumeric() {
        AuthenticatedActor resident = new AuthenticatedActor(
                "2001", "resident", Set.of(RoleCode.RESIDENT), Set.of("W1"), "1001", "JWT");
        assertThat(DischargeRules.requirePayerUserId("88001", resident)).isEqualTo(88001L);
        assertThatThrownBy(() -> DischargeRules.requirePayerUserId("2001", resident))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> DischargeRules.requirePayerUserId("P-10001", resident))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> DischargeRules.requirePayerUserId("02001", resident))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> DischargeRules.requireAdjustable(
                new BigDecimal("1000000000.000"), new BigDecimal("1.00"), new BigDecimal("1000000000.00")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> DischargeRules.requireAdjustable(
                new BigDecimal("1.000"), new BigDecimal("10000000000.00"), new BigDecimal("10000000000.00")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> DischargeRules.requireReason("x".repeat(501)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        DischargeRules.requireReason("x".repeat(500));
    }
}
