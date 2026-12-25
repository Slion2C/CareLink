package com.carelink.inpatient.application.order;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 按上海日历把长期医嘱拆成确定性的 (planDate, sequenceNo)。
 * STAT / PRN 只生成一条 ONCE，计划时间等于开始时间。
 */
public final class OrderFrequencyPlanner {

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private OrderFrequencyPlanner() {
    }

    public record Slot(LocalDate planDate, int sequenceNo, LocalDateTime plannedTimeUtc, String cycleCode) {
    }

    public static List<Slot> split(String orderType, OffsetDateTime startTime, String frequencyCode, Integer durationDays) {
        if (startTime == null) {
            throw new DomainExceptions.ValidationException("开始时间不能为空");
        }
        LocalDate startDate = startTime.atZoneSameInstant(SHANGHAI).toLocalDate();
        if ("STAT".equals(orderType) || "PRN".equals(orderType)) {
            return List.of(new Slot(startDate, 1, utc(startTime), "ONCE"));
        }
        if (!"LONG".equals(orderType)) {
            throw new DomainExceptions.ValidationException("医嘱类型不在允许范围内");
        }
        int days = durationDays == null ? 1 : durationDays;
        if (days < 1 || days > 30) {
            throw new DomainExceptions.ValidationException("疗程天数必须在 1 到 30 之间");
        }
        Schedule schedule = schedule(frequencyCode);
        List<Slot> slots = new ArrayList<>();
        for (int day = 0; day < days; day++) {
            if (schedule.alternateDay() && day % 2 != 0) {
                continue;
            }
            LocalDate date = startDate.plusDays(day);
            int sequence = 1;
            for (LocalTime time : schedule.times()) {
                ZonedDateTime wall = ZonedDateTime.of(date, time, SHANGHAI);
                slots.add(new Slot(date, sequence++, utc(wall.toOffsetDateTime()), schedule.cycleCode()));
            }
        }
        return List.copyOf(slots);
    }

    private static Schedule schedule(String frequencyCode) {
        String code = frequencyCode == null || frequencyCode.isBlank() ? "QD" : frequencyCode.trim().toUpperCase();
        return switch (code) {
            case "QD", "DAILY" -> new Schedule(List.of(LocalTime.of(9, 0)), "DAILY", false);
            case "BID" -> new Schedule(List.of(LocalTime.of(9, 0), LocalTime.of(17, 0)), "BID", false);
            case "TID" -> new Schedule(List.of(LocalTime.of(8, 0), LocalTime.of(14, 0), LocalTime.of(20, 0)), "TID", false);
            case "QOD" -> new Schedule(List.of(LocalTime.of(9, 0)), "QOD", true);
            // Phase 5 小时频次与每晚：上海墙钟确定性时刻，跨日按 planDate 逐日生成（0 点属当日）。
            case "Q4H" -> new Schedule(times(0, 4, 8, 12, 16, 20), "Q4H", false);
            case "Q6H" -> new Schedule(times(0, 6, 12, 18), "Q6H", false);
            case "Q8H" -> new Schedule(times(6, 14, 22), "Q8H", false);
            case "Q12H" -> new Schedule(times(8, 20), "Q12H", false);
            case "QN" -> new Schedule(List.of(LocalTime.of(21, 0)), "QN", false);
            default -> throw new DomainExceptions.ValidationException("频次不在允许范围内");
        };
    }

    private static List<LocalTime> times(int... hours) {
        List<LocalTime> result = new ArrayList<>(hours.length);
        for (int hour : hours) {
            result.add(LocalTime.of(hour, 0));
        }
        return List.copyOf(result);
    }

    static LocalDateTime utc(OffsetDateTime time) {
        return LocalDateTime.ofInstant(time.toInstant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private record Schedule(List<LocalTime> times, String cycleCode, boolean alternateDay) {
    }
}
