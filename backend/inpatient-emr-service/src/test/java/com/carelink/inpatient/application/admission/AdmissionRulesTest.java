package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdmissionRulesTest {

    @Test
    void insuranceUnknownStaysNullAndOverrideIsComputedOnTheServer() {
        assertThat(AdmissionRules.insurance(null, null))
                .isEqualTo(new AdmissionRules.InsuranceSnapshot(null, false));
        assertThat(AdmissionRules.insurance("  ", "EMPLOYEE_MI"))
                .isEqualTo(new AdmissionRules.InsuranceSnapshot("EMPLOYEE_MI", false));
        assertThat(AdmissionRules.insurance("EMPLOYEE_MI", "EMPLOYEE_MI"))
                .isEqualTo(new AdmissionRules.InsuranceSnapshot("EMPLOYEE_MI", false));
        assertThat(AdmissionRules.insurance("COMMERCIAL", "EMPLOYEE_MI"))
                .isEqualTo(new AdmissionRules.InsuranceSnapshot("COMMERCIAL", true));
        assertThat(AdmissionRules.insurance("SELF_PAY", null).insuranceType()).isEqualTo("SELF_PAY");
        assertThat(AdmissionRules.insurance(null, null).insuranceType()).isNull();
    }

    @Test
    void admissionTypeAndBusinessNumbersFollowShanghaiDate() {
        assertThat(AdmissionRules.admissionType("OUTPATIENT")).isEqualTo("ELECTIVE");
        assertThat(AdmissionRules.admissionType("EMERGENCY")).isEqualTo("EMERGENCY");
        assertThat(AdmissionRules.admissionType("INTERNAL")).isEqualTo("TRANSFER");

        Instant nextDay = Instant.parse("2026-12-19T16:30:00Z");
        Instant sameDay = Instant.parse("2026-12-19T02:00:00Z");
        assertThat(AdmissionRules.applyNo(nextDay, "NODE01", 7)).startsWith("ZYSQ20261220");
        assertThat(AdmissionRules.inpatientNo(sameDay, "NODE01", 8)).startsWith("IP20261219");
        assertThat(AdmissionRules.applyNo(sameDay, "NODE01", 1)).hasSizeLessThanOrEqualTo(32);
        assertThat(AdmissionRules.inpatientNo(sameDay, "NODE01", 1)).hasSizeLessThanOrEqualTo(32);
        assertThat(AdmissionRules.applyNo(sameDay, "NODE01", 1)).isNotEqualTo(AdmissionRules.applyNo(sameDay, "NODE01", 2));
    }

    @Test
    void oneInstantKeepsTheShanghaiDateAcrossMidnightAndWithin32() {
        Instant midnight = Instant.parse("2026-12-19T16:00:00Z");
        Instant beforeMidnight = Instant.parse("2026-12-19T15:59:59Z");
        assertThat(AdmissionRules.applyNo(midnight, "ABC123", 1)).isEqualTo("ZYSQ20261220ABC123000001");
        assertThat(AdmissionRules.applyNo(beforeMidnight, "ABC123", 1)).isEqualTo("ZYSQ20261219ABC123000001");
        assertThat(AdmissionRules.inpatientNo(midnight, "ABC123", 9)).isEqualTo("IP20261220ABC123000009");
        assertThat(AdmissionRules.inpatientNo(beforeMidnight, "ABC123", 9)).isEqualTo("IP20261219ABC123000009");
        assertThat(AdmissionRules.applyNo(midnight, "ABC123", 1)).hasSizeLessThanOrEqualTo(32);
        assertThat(AdmissionRules.inpatientNo(midnight, "ABC123", 1)).hasSizeLessThanOrEqualTo(32);
        assertThat(AdmissionRules.applyNo(midnight, "AAAAAA", 1))
                .isNotEqualTo(AdmissionRules.applyNo(midnight, "BBBBBB", 1));
        assertThat(AdmissionRules.nodeToken(new SecureRandom())).matches("[0-9A-Z]{6}");
    }

    @Test
    void likePatternTreatsWildcardCharactersAsLiterals() {
        assertThat(AdmissionRules.likePattern(" 100% ")).isEqualTo("%100!%%");
        assertThat(AdmissionRules.likePattern("_")).isEqualTo("%!_%");
        assertThat(AdmissionRules.likePattern("\\")).isEqualTo("%\\%");
        assertThat(AdmissionRules.likePattern("100%_!")).isEqualTo("%100!%!_!!%");
    }

    @Test
    void numberCollisionRetriesAndApplicationUniqueKeyDoesNot() {
        AtomicInteger numberAttempts = new AtomicInteger();
        AdmissionRules.insertRetryingNumber(
                () -> { },
                () -> {
                    if (numberAttempts.incrementAndGet() < 3) {
                        throw new DuplicateKeyException(
                                "Unique index or primary key violation: \"PUBLIC.UK_APPLICATION_NO_INDEX_8 ON PUBLIC.INPATIENT_APPLICATION(APPLY_NO) VALUES ('ZYSQ20261220ABC123000001'\"");
                    }
                    return 1;
                },
                () -> "ZYSQ20261220ABC123000001",
                "申请单号已存在",
                "申请单已存在"
        );
        assertThat(numberAttempts).hasValue(3);

        AtomicInteger listedColumns = new AtomicInteger();
        AdmissionRules.insertRetryingNumber(
                () -> { },
                () -> {
                    if (listedColumns.incrementAndGet() == 1) {
                        throw new DuplicateKeyException(
                                "Duplicate entry 'IP20261219ABC123000009' for key 'uk_encounter_inpatient_no'. "
                                        + "INSERT INTO inpatient_encounter (id, application_id, inpatient_no) VALUES (1, 42, 'IP20261219ABC123000009')");
                    }
                    return 1;
                },
                () -> "IP20261219ABC123000009",
                "住院号已存在",
                "该申请已生成住院记录"
        );
        assertThat(listedColumns).hasValue(2);

        AtomicInteger fallback = new AtomicInteger();
        AdmissionRules.insertRetryingNumber(
                () -> { },
                () -> {
                    if (fallback.incrementAndGet() == 1) {
                        throw new DuplicateKeyException("duplicate value ZYSQ20261220ABC123000003");
                    }
                    return 1;
                },
                () -> "ZYSQ20261220ABC123000003",
                "申请单号已存在",
                "申请单已存在"
        );
        assertThat(fallback).hasValue(2);

        AtomicInteger fatal = new AtomicInteger();
        assertThatThrownBy(() -> AdmissionRules.insertRetryingNumber(
                () -> { },
                () -> {
                    fatal.incrementAndGet();
                    throw new DuplicateKeyException(
                            "Unique index or primary key violation: \"PUBLIC.UK_ENCOUNTER_APPLICATION_INDEX_2 ON PUBLIC.INPATIENT_ENCOUNTER(APPLICATION_ID NULLS DISTINCT) VALUES (42)\"");
                },
                () -> "IP20261219ABC123000001",
                "住院号已存在",
                "该申请已生成住院记录"
        )).isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessage("该申请已生成住院记录");
        assertThat(fatal).hasValue(1);

        AtomicInteger unknown = new AtomicInteger();
        assertThatThrownBy(() -> AdmissionRules.insertRetryingNumber(
                () -> { },
                () -> {
                    unknown.incrementAndGet();
                    throw new DuplicateKeyException("Duplicate entry 'x' for key 'uk_other'");
                },
                () -> "IP20261219ABC123000001",
                "住院号已存在",
                "该申请已生成住院记录"
        )).isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessage("该申请已生成住院记录");
        assertThat(unknown).hasValue(1);

        AtomicInteger exhausted = new AtomicInteger();
        assertThatThrownBy(() -> AdmissionRules.insertRetryingNumber(
                () -> { },
                () -> {
                    exhausted.incrementAndGet();
                    throw new DuplicateKeyException("Unique index or primary key violation: UK_ENCOUNTER_INPATIENT_NO");
                },
                () -> "IP1",
                "住院号已存在",
                "该申请已生成住院记录"
        )).isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessage("住院号已存在");
        assertThat(exhausted).hasValue(3);
    }
}
