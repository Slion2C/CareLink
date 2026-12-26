package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.config.DemoSeedNumbers;
import com.carelink.inpatient.infrastructure.config.DemoSeedTimes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DemoSeedNumbersTest {

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    @Test
    @DisplayName("种子编号为真实格式且日期段取业务相对日期、无 DEMO 字样")
    void seedNumbersUseRealFormatWithRelativeDates() {
        LocalDate today = DemoSeedTimes.today();
        assertThat(DemoSeedNumbers.inpatientNo(1))
                .isEqualTo("IP-" + today.minusDays(2).format(DAY) + "-1001");
        assertThat(DemoSeedNumbers.inpatientNo(4))
                .isEqualTo("IP-" + today.format(DAY) + "-1004");
        assertThat(DemoSeedNumbers.orderNo(3))
                .isEqualTo("ORD-" + today.format(DAY) + "-1003");
        assertThat(DemoSeedNumbers.orderNo(5))
                .isEqualTo("ORD-" + today.minusDays(2).format(DAY) + "-1005");
        assertThat(DemoSeedNumbers.applicationNo(8))
                .isEqualTo("ZYSQ-" + today.minusDays(4).format(DAY) + "-1008");
        assertThat(DemoSeedNumbers.criticalAlertNo(4))
                .isEqualTo("CVA-" + today.minusDays(2).format(DAY) + "-1004");
        assertThat(DemoSeedNumbers.emrNo(today.minusDays(3), 1305))
                .isEqualTo("EMR-" + today.minusDays(3).format(DAY) + "-1305");
        assertThat(DemoSeedNumbers.no("SETTLE", today, 1001))
                .isEqualTo("SETTLE-" + today.format(DAY) + "-1001");
    }

    @Test
    @DisplayName("种子编号流水唯一且尾号模式可跨日期匹配同一行")
    void seedNumbersAreUniqueAndTailPatternMatchesAcrossDates() {
        Set<String> numbers = new HashSet<>();
        for (int i = 1; i <= 4; i++) {
            assertThat(numbers.add(DemoSeedNumbers.inpatientNo(i))).isTrue();
        }
        for (int i = 1; i <= 10; i++) {
            assertThat(numbers.add(DemoSeedNumbers.orderNo(i))).isTrue();
        }
        for (int i = 1; i <= 8; i++) {
            assertThat(numbers.add(DemoSeedNumbers.applicationNo(i))).isTrue();
        }
        assertThat(numbers).noneMatch(no -> no.contains("DEMO"));
        assertThat(DemoSeedNumbers.tailPattern("IP", 1001)).isEqualTo("IP-%-1001");
        assertThatThrownBy(() -> DemoSeedNumbers.inpatientNo(9))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
