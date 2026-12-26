package com.carelink.inpatient.infrastructure.config;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * 演示种子相对锚定工具（第三批）：固定钟点种子按当前时刻封顶/顺延，
 * 保证任意时段启动/重置都自洽——已完成不晚于 now、执行中开始距 now 不足 2 小时、
 * 待执行在 now 之后且仍落在今日（护理任务按今日日期查询，顺延到明日会从今日队列消失；
 * 仅 23:50 后剩余时段不足时才溢出到次日凌晨）。
 * 库内时间统一 UTC，业务日界按 Asia/Shanghai；入参/出参均为 UTC LocalDateTime。
 * 封顶模式与病历 seedRecordCreatedAt 一致：固定时点晚于 now 时回退到 now 之前。
 */
public final class DemoSeedTimes {

    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private DemoSeedTimes() {
    }

    public static LocalDate today() {
        return LocalDate.now(SHANGHAI);
    }

    public static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    /** 上海业务日期 + 钟点 → UTC。 */
    public static LocalDateTime shanghaiAt(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute)
                .atZone(SHANGHAI)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    /** UTC 时刻对应的上海业务日期。 */
    public static LocalDate shanghaiDate(LocalDateTime utc) {
        return utc.atZone(ZoneOffset.UTC).withZoneSameInstant(SHANGHAI).toLocalDate();
    }

    /**
     * 已发生事件封顶：取固定时点与 now-minutesAgo 的较早者（清晨固定时点尚在未来时回退），
     * 且不早于今日 floorMinuteOfDay 分钟（深夜回退不跨到昨日，保证今日任务仍在今日），
     * 结果恒不晚于 now。
     */
    public static LocalDateTime pastToday(
            LocalDateTime fixedUtc, LocalDateTime nowUtc, long minutesAgo, int floorMinuteOfDay) {
        LocalDateTime candidate = fixedUtc.isBefore(nowUtc.minusMinutes(minutesAgo))
                ? fixedUtc : nowUtc.minusMinutes(minutesAgo);
        LocalDateTime floor = shanghaiAt(shanghaiDate(nowUtc), 0, 0).plusMinutes(floorMinuteOfDay);
        if (candidate.isBefore(floor)) {
            candidate = floor;
        }
        return candidate.isAfter(nowUtc) ? nowUtc : candidate;
    }

    /** 已发生事件封顶（允许落到昨日，如深夜的入院申请提交）：不晚于 now-minutesAgo。 */
    public static LocalDateTime pastCapped(LocalDateTime fixedUtc, LocalDateTime nowUtc, long minutesAgo) {
        LocalDateTime cap = nowUtc.minusMinutes(minutesAgo);
        return fixedUtc.isBefore(cap) ? fixedUtc : cap;
    }

    /**
     * 待执行顺延：固定时点已过则顺延到 now+offsetMinutes；
     * 压缩进今日剩余时段（不晚于今日 23:55 减 capSlackMinutes，多条待执行按 slack 错开），
     * 仅当 now 已逼近午夜、今日剩余不足 5 分钟时才溢出到 now+5 分钟（次日凌晨）。
     */
    public static LocalDateTime futureToday(
            LocalDateTime fixedUtc, LocalDateTime nowUtc, long offsetMinutes, int capSlackMinutes) {
        LocalDateTime candidate = fixedUtc.isAfter(nowUtc.plusMinutes(offsetMinutes))
                ? fixedUtc : nowUtc.plusMinutes(offsetMinutes);
        LocalDateTime cap = shanghaiAt(shanghaiDate(nowUtc), 23, 55).minusMinutes(capSlackMinutes);
        if (candidate.isAfter(cap)) {
            candidate = cap;
        }
        if (!candidate.isAfter(nowUtc)) {
            candidate = nowUtc.plusMinutes(5);
        }
        return candidate;
    }

    /**
     * 执行中开始时间：固定开始时点落在 [now-110 分钟, now] 内则保留；
     * 否则（清晨尚在未来 / 晚上已执行十余小时）锚定到 now-35 分钟，深夜不跨到昨日。
     */
    public static LocalDateTime inProgressStartedAt(LocalDateTime fixedUtc, LocalDateTime nowUtc) {
        if (!fixedUtc.isAfter(nowUtc) && !fixedUtc.isBefore(nowUtc.minusMinutes(110))) {
            return fixedUtc;
        }
        LocalDateTime candidate = nowUtc.minusMinutes(35);
        LocalDateTime floor = shanghaiAt(shanghaiDate(nowUtc), 0, 3);
        if (candidate.isBefore(floor)) {
            candidate = floor;
        }
        return candidate.isAfter(nowUtc) ? nowUtc : candidate;
    }

    /** 两时刻较早者（已完成任务执行时刻封顶到 now 用）。 */
    public static LocalDateTime earlier(LocalDateTime left, LocalDateTime right) {
        return left.isBefore(right) ? left : right;
    }

    /** 上海当前钟点是否在门诊开诊时段（08:00–17:30）。 */
    public static boolean clinicOpen(LocalTime shanghaiTime) {
        return !shanghaiTime.isBefore(LocalTime.of(8, 0))
                && !shanghaiTime.isAfter(LocalTime.of(17, 30));
    }
}
