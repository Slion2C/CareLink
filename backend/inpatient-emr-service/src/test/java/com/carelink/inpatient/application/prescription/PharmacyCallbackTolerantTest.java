package com.carelink.inpatient.application.prescription;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 李组药房回写宽容口径（2026-12-30 实测）：checkInTime 空格分隔墙钟时间
 * 曾整单 400；药师最终决定从 CHECKED_IN 直达 REVIEWED 曾被状态机拦。
 */
class PharmacyCallbackTolerantTest {

    @Test
    @DisplayName("空格分隔与毫秒时间戳时间可解析，非法时间仍拒绝")
    void tolerantTimeParsing() {
        assertThat(PrescriptionDomainSupport.parseOptionalTime("2026-12-30 12:29:22", "checkInTime"))
                .isEqualTo(LocalDateTime.of(2026, 12, 30, 12, 29, 22));
        assertThat(PrescriptionDomainSupport.parseOptionalTime("2026-12-30T12:29:22+08:00", "checkInTime"))
                .isEqualTo(LocalDateTime.of(2026, 12, 30, 4, 29, 22));
        assertThat(PrescriptionDomainSupport.parseOptionalTime("1798597332361", "checkInTime"))
                .isNotNull();
        // 李组 Instant 小数纪元秒（2026-12-30 药房回写实测 400 根因）
        assertThat(PrescriptionDomainSupport.parseOptionalTime("1798604962.123456789", "checkInTime"))
                .isEqualTo(LocalDateTime.of(2026, 12, 30, 4, 29, 22, 123_000_000));
        assertThat(PrescriptionDomainSupport.parseOptionalTime("1798604962", "checkInTime"))
                .isEqualTo(LocalDateTime.of(2026, 12, 30, 4, 29, 22));
        assertThatThrownBy(() -> PrescriptionDomainSupport.parseOptionalTime("昨天", "checkInTime"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    @DisplayName("状态只许向前：跳级放行，倒退与终态拒绝")
    void forwardOnlyTransitions() {
        assertThat(PrescriptionPharmacyStatusValidator.allowedTransition("CHECKED_IN", "REVIEWED")).isTrue();
        assertThat(PrescriptionPharmacyStatusValidator.allowedTransition("CONFIRMED", "REVIEWED")).isTrue();
        assertThat(PrescriptionPharmacyStatusValidator.allowedTransition("REVIEWED", "DISPENSED")).isTrue();
        assertThat(PrescriptionPharmacyStatusValidator.allowedTransition("CHECKED_IN", "REJECTED")).isTrue();
        assertThat(PrescriptionPharmacyStatusValidator.allowedTransition("REVIEWED", "CHECKED_IN")).isFalse();
        assertThat(PrescriptionPharmacyStatusValidator.allowedTransition("DISPENSED", "REJECTED")).isFalse();
        assertThat(PrescriptionPharmacyStatusValidator.allowedTransition("CHECKED_IN", "CHECKED_IN")).isFalse();
    }
}
