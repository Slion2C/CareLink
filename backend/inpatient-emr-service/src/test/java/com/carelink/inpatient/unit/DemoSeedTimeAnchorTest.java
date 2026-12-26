package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.config.DemoSeedTimes;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 第三批：演示种子相对 now 锚定——任意时段已完成不晚于 now、执行中不足 2 小时、
 * 待执行在 now 之后且仍在今日；门诊队列三时段自洽；历史处方挂号为 3 天前已就诊。
 */
class DemoSeedTimeAnchorTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 26);

    private static LocalDateTime shanghai(int hour, int minute) {
        return DemoSeedTimes.shanghaiAt(DAY, hour, minute);
    }

    @Test
    void nursingAnchorsHoldAtEveryHour() {
        for (int hour = 0; hour < 24; hour++) {
            for (int minute : new int[]{0, 30, 58}) {
                LocalDateTime now = shanghai(hour, minute);
                // 已完成封顶：不晚于 now、仍在今日
                LocalDateTime completed = DemoSeedTimes.pastToday(shanghai(8, 30), now, 90, 5);
                assertThat(completed).as("completed at %s:%s", hour, minute)
                        .isBeforeOrEqualTo(now);
                assertThat(DemoSeedTimes.shanghaiDate(completed)).isEqualTo(DAY);
                // 执行中：开始不晚于 now 且距 now 不足 2 小时
                LocalDateTime started = DemoSeedTimes.inProgressStartedAt(shanghai(9, 2), now);
                assertThat(started).as("started at %s:%s", hour, minute)
                        .isBeforeOrEqualTo(now)
                        .isAfter(now.minusHours(2));
                // 待执行：now 之后；23:50 前仍在今日
                LocalDateTime pending = DemoSeedTimes.futureToday(shanghai(10, 0), now, 45, 50);
                assertThat(pending).as("pending at %s:%s", hour, minute).isAfter(now);
                if (hour < 23 || minute < 50) {
                    assertThat(DemoSeedTimes.shanghaiDate(pending)).isEqualTo(DAY);
                }
            }
        }
    }

    @Test
    void daytimeFixedTimesArePreserved() {
        LocalDateTime noon = shanghai(12, 0);
        assertThat(DemoSeedTimes.pastToday(shanghai(8, 30), noon, 90, 5)).isEqualTo(shanghai(8, 30));
        assertThat(DemoSeedTimes.futureToday(shanghai(14, 0), noon, 105, 40)).isEqualTo(shanghai(14, 0));
        LocalDateTime morning = shanghai(9, 30);
        assertThat(DemoSeedTimes.inProgressStartedAt(shanghai(9, 2), morning)).isEqualTo(shanghai(9, 2));
    }

    @Test
    void outpatientQueueMatchesClinicHours() {
        StubOutpatientPort port = new StubOutpatientPort();

        // 深夜/清晨：今日预约未签到，无候诊
        port.seedLocalDemoQueue(DAY, DAY.atTime(0, 30));
        OutpatientPort.OutpatientCallQueueView night = port.getCallQueue("3001", DAY);
        assertThat(night.waiting()).isEmpty();
        assertThat(night.currentCall()).isNull();
        assertThat(port.getRegistrationSummary("60001", "10001").status()).isEqualTo("RESERVED");

        // 开诊时段：已签到候诊
        port.seedLocalDemoQueue(DAY, DAY.atTime(10, 0));
        OutpatientPort.OutpatientCallQueueView clinic = port.getCallQueue("3001", DAY);
        assertThat(clinic.waiting()).hasSize(3);

        // 晚间：今日上午已就诊，无候诊堆积
        port.seedLocalDemoQueue(DAY, DAY.atTime(22, 0));
        OutpatientPort.OutpatientCallQueueView evening = port.getCallQueue("3001", DAY);
        assertThat(evening.waiting()).isEmpty();
        assertThat(port.getRegistrationSummary("60001", "10001").status()).isEqualTo("VISITED");
        assertThat(port.getRegistrationSummary("60004", "10005").status()).isEqualTo("VISITED");
    }

    @Test
    void historicalPrescriptionRegistrationIsThreeDaysAgoVisited() {
        StubOutpatientPort port = new StubOutpatientPort();
        OutpatientPort.RegistrationSummary summary = port.getRegistrationSummary("59004", "10005");
        assertThat(summary.status()).isEqualTo("VISITED");
        assertThat(summary.visitDate())
                .isEqualTo(LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(3));
        assertThat(port.isVisitValid("59004", "10005", summary.visitDate()).valid()).isTrue();
        assertThat(port.isVisitValid("59004", "10001", null).valid()).isFalse();
    }

    @Test
    void seedEntriesCoverAllDemoRegistrations() {
        StubOutpatientPort port = new StubOutpatientPort();
        port.seedLocalDemoQueue(DAY, DAY.atTime(0, 30));
        List<String> ids = port.listAllEntriesForDate(DAY).stream()
                .map(OutpatientPort.OutpatientCallView::registrationId)
                .toList();
        assertThat(ids).containsExactlyInAnyOrder(
                "60001", "60002", "60003", "60004", "60005", "60011", "60012");
    }
}
