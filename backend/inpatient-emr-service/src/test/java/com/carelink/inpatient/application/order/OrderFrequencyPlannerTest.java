package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.order.OrderFrequencyPlanner.Slot;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderFrequencyPlannerTest {

    private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-20T01:00:00Z");

    @Test
    void splitsLongOrdersByShanghaiCalendarAndKeepsTheStartSlot() {
        List<Slot> qd = OrderFrequencyPlanner.split("LONG", START, "QD", 3);
        assertThat(qd).hasSize(3);
        assertThat(qd).extracting(Slot::planDate).containsExactly(
                LocalDate.parse("2026-12-20"),
                LocalDate.parse("2026-12-21"),
                LocalDate.parse("2026-12-22")
        );
        assertThat(qd).allSatisfy(slot -> {
            assertThat(slot.sequenceNo()).isEqualTo(1);
            assertThat(slot.cycleCode()).isEqualTo("DAILY");
            assertThat(slot.plannedTimeUtc().getHour()).isEqualTo(1);
        });

        List<Slot> bid = OrderFrequencyPlanner.split("LONG", START, "BID", 2);
        assertThat(bid).hasSize(4);
        assertThat(bid).extracting(Slot::planDate).containsExactly(
                LocalDate.parse("2026-12-20"),
                LocalDate.parse("2026-12-20"),
                LocalDate.parse("2026-12-21"),
                LocalDate.parse("2026-12-21")
        );
        assertThat(bid).extracting(Slot::sequenceNo).containsExactly(1, 2, 1, 2);
        assertThat(bid.get(0).plannedTimeUtc()).isEqualTo(LocalDateTime.parse("2026-12-20T01:00:00"));
        assertThat(bid.get(1).plannedTimeUtc()).isEqualTo(LocalDateTime.parse("2026-12-20T09:00:00"));
        assertThat(bid).allSatisfy(slot -> assertThat(slot.cycleCode()).isEqualTo("BID"));

        List<Slot> tid = OrderFrequencyPlanner.split("LONG", START, "tid", 1);
        assertThat(tid).extracting(Slot::plannedTimeUtc).containsExactly(
                LocalDateTime.parse("2026-12-20T00:00:00"),
                LocalDateTime.parse("2026-12-20T06:00:00"),
                LocalDateTime.parse("2026-12-20T12:00:00")
        );
        assertThat(tid).extracting(Slot::sequenceNo).containsExactly(1, 2, 3);
        assertThat(OrderRules.shiftCode(tid.get(0).plannedTimeUtc())).isEqualTo("DAY");
        assertThat(OrderRules.shiftCode(tid.get(1).plannedTimeUtc())).isEqualTo("DAY");
        assertThat(OrderRules.shiftCode(tid.get(2).plannedTimeUtc())).isEqualTo("EVENING");

        List<Slot> qod = OrderFrequencyPlanner.split("LONG", START, "QOD", 5);
        assertThat(qod).extracting(Slot::planDate).containsExactly(
                LocalDate.parse("2026-12-20"),
                LocalDate.parse("2026-12-22"),
                LocalDate.parse("2026-12-24")
        );
        assertThat(qod).allSatisfy(slot -> assertThat(slot.cycleCode()).isEqualTo("QOD"));

        List<Slot> defaults = OrderFrequencyPlanner.split("LONG", START, " ", null);
        assertThat(defaults).hasSize(1);
        assertThat(defaults.get(0).cycleCode()).isEqualTo("DAILY");
        assertThat(defaults.get(0).planDate()).isEqualTo(LocalDate.parse("2026-12-20"));
    }

    @Test
    void statAndPrnUseTheStartInstantAndShanghaiDate() {
        List<Slot> stat = OrderFrequencyPlanner.split("STAT", START, null, null);
        assertThat(stat).containsExactly(new Slot(
                LocalDate.parse("2026-12-20"), 1, LocalDateTime.parse("2026-12-20T01:00:00"), "ONCE"));

        OffsetDateTime late = OffsetDateTime.parse("2026-12-20T16:30:00Z");
        List<Slot> prn = OrderFrequencyPlanner.split("PRN", late, "BID", 9);
        assertThat(prn).containsExactly(new Slot(
                LocalDate.parse("2026-12-21"), 1, LocalDateTime.parse("2026-12-20T16:30:00"), "ONCE"));
        assertThat(OrderRules.shiftCode(prn.get(0).plannedTimeUtc())).isEqualTo("NIGHT");
    }

    @Test
    void rejectsOutOfRangeDurationAndUnknownFrequency() {
        assertThatThrownBy(() -> OrderFrequencyPlanner.split("LONG", START, "QD", 0))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> OrderFrequencyPlanner.split("LONG", START, "QD", 31))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> OrderFrequencyPlanner.split("LONG", START, "Q5H", 1))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> OrderFrequencyPlanner.split("LONG", START, "Q2H", 1))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> OrderFrequencyPlanner.split("LONG", START, "HS", 1))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void splitsHourlyAndNightlyFrequenciesByShanghaiWallClock() {
        // START = 2026-12-20 09:00 上海。Q8H 6/14/22 上海 = 前日22/06/14 UTC。
        List<Slot> q8h = OrderFrequencyPlanner.split("LONG", START, "Q8H", 5);
        assertThat(q8h).hasSize(15);
        assertThat(q8h.subList(0, 3)).extracting(Slot::plannedTimeUtc).containsExactly(
                LocalDateTime.parse("2026-12-19T22:00:00"),
                LocalDateTime.parse("2026-12-20T06:00:00"),
                LocalDateTime.parse("2026-12-20T14:00:00")
        );
        assertThat(q8h.subList(0, 3)).extracting(Slot::planDate)
                .containsOnly(LocalDate.parse("2026-12-20"));
        assertThat(q8h.subList(0, 3)).extracting(Slot::sequenceNo).containsExactly(1, 2, 3);
        assertThat(q8h.get(14).planDate()).isEqualTo(LocalDate.parse("2026-12-24"));
        assertThat(q8h).allSatisfy(slot -> assertThat(slot.cycleCode()).isEqualTo("Q8H"));

        List<Slot> q4h = OrderFrequencyPlanner.split("LONG", START, "q4h", 1);
        assertThat(q4h).extracting(Slot::plannedTimeUtc).containsExactly(
                LocalDateTime.parse("2026-12-19T16:00:00"),
                LocalDateTime.parse("2026-12-19T20:00:00"),
                LocalDateTime.parse("2026-12-20T00:00:00"),
                LocalDateTime.parse("2026-12-20T04:00:00"),
                LocalDateTime.parse("2026-12-20T08:00:00"),
                LocalDateTime.parse("2026-12-20T12:00:00")
        );
        assertThat(q4h).extracting(Slot::planDate).containsOnly(LocalDate.parse("2026-12-20"));

        List<Slot> q6h = OrderFrequencyPlanner.split("LONG", START, "Q6H", 2);
        assertThat(q6h).hasSize(8);
        assertThat(q6h.subList(0, 4)).extracting(Slot::plannedTimeUtc).containsExactly(
                LocalDateTime.parse("2026-12-19T16:00:00"),
                LocalDateTime.parse("2026-12-19T22:00:00"),
                LocalDateTime.parse("2026-12-20T04:00:00"),
                LocalDateTime.parse("2026-12-20T10:00:00")
        );
        assertThat(q6h.get(4).planDate()).isEqualTo(LocalDate.parse("2026-12-21"));

        List<Slot> q12h = OrderFrequencyPlanner.split("LONG", START, "Q12H", 1);
        assertThat(q12h).extracting(Slot::plannedTimeUtc).containsExactly(
                LocalDateTime.parse("2026-12-20T00:00:00"),
                LocalDateTime.parse("2026-12-20T12:00:00")
        );

        // QN 每晚 21:00 上海 = 13:00 UTC，跨月不漂移。
        OffsetDateTime jan31 = OffsetDateTime.parse("2027-01-31T01:00:00Z");
        List<Slot> qn = OrderFrequencyPlanner.split("LONG", jan31, "QN", 2);
        assertThat(qn).extracting(Slot::planDate).containsExactly(
                LocalDate.parse("2027-01-31"), LocalDate.parse("2027-02-01"));
        assertThat(qn).extracting(Slot::plannedTimeUtc).containsExactly(
                LocalDateTime.parse("2027-01-31T13:00:00"),
                LocalDateTime.parse("2027-02-01T13:00:00")
        );
        assertThat(qn).allSatisfy(slot -> {
            assertThat(slot.cycleCode()).isEqualTo("QN");
            assertThat(OrderRules.shiftCode(slot.plannedTimeUtc())).isEqualTo("EVENING");
        });
    }

    @Test
    void durationBoundariesOneAndThirtyDaysAndQodDoesNotRegress() {
        assertThat(OrderFrequencyPlanner.split("LONG", START, "Q4H", 1)).hasSize(6);
        assertThat(OrderFrequencyPlanner.split("LONG", START, "Q4H", 30)).hasSize(180);
        assertThat(OrderFrequencyPlanner.split("LONG", START, "QN", 30)).hasSize(30);
        List<Slot> qod30 = OrderFrequencyPlanner.split("LONG", START, "QOD", 30);
        assertThat(qod30).hasSize(15);
        assertThat(qod30.get(14).planDate()).isEqualTo(LocalDate.parse("2027-01-17"));
        // 上海午夜前开始：startDate 按上海日历，0 点槽位属当日。
        OffsetDateTime beforeMidnight = OffsetDateTime.parse("2026-12-20T15:30:00Z");
        List<Slot> q6h = OrderFrequencyPlanner.split("LONG", beforeMidnight, "Q6H", 1);
        assertThat(q6h.get(0).planDate()).isEqualTo(LocalDate.parse("2026-12-20"));
        assertThat(q6h.get(0).plannedTimeUtc()).isEqualTo(LocalDateTime.parse("2026-12-19T16:00:00"));
    }

    @Test
    void mapsDrugRoutesToInjectionAndLeavesOtherDrugsAsMedication() {
        assertThat(OrderRules.taskType("DRUG", "IVGTT")).isEqualTo("INJECTION");
        assertThat(OrderRules.taskType("DRUG", "IM")).isEqualTo("INJECTION");
        assertThat(OrderRules.taskType("DRUG", "PO")).isEqualTo("MEDICATION");
        assertThat(OrderRules.taskType("DRUG", null)).isEqualTo("MEDICATION");
        assertThat(OrderRules.taskType("LAB", null)).isEqualTo("LAB_COLLECT");
        assertThat(OrderRules.taskType("EXAM", null)).isEqualTo("EXAM_TRANSPORT");
        assertThat(OrderRules.taskType("NURSING", null)).isEqualTo("NURSING_CARE");
        assertThat(OrderRules.taskType("TREATMENT", null)).isEqualTo("MONITORING");
    }
}
