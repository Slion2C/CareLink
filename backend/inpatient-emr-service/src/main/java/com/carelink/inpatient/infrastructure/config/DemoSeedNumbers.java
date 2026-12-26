package com.carelink.inpatient.infrastructure.config;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 种子业务编号：真实单号格式 {@code 前缀-yyyyMMdd-流水}，日期段取该业务事件的
 * 种子相对日期（如入院日 = 今日-2），流水段为固定种子流水（1001 起，与当日
 * 自然流水错开）。编号随相对日期逐日滚动，种子 upsert 因此不能按完整编号查重：
 * 一律按「前缀 + 固定流水尾号」匹配既有行（含旧 DEMO 编号），命中后把编号
 * 迁移为当日新号，行 id 不变、引用不断、跨日重种不产生重复行。
 */
public final class DemoSeedNumbers {

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private DemoSeedNumbers() {
    }

    /** 通用单号：前缀-事件日期-流水，如 ORD-20261225-1003。 */
    public static String no(String prefix, LocalDate eventDate, int sequence) {
        return prefix + "-" + eventDate.format(DAY) + "-" + sequence;
    }

    /**
     * upsert 查重尾号模式：匹配任意日期段的同流水编号，如 {@code IP-%-1001}。
     * 生产单号为紧凑格式（IP20261225…无连字符），不会误命中用户新建单据。
     */
    public static String tailPattern(String prefix, int sequence) {
        return prefix + "-%-" + sequence;
    }

    // ---- 住院号：1=张心远（今日-2 入院）2=周过敏（今日-1）3=孙降级（今日-4）4=预住院（今日接收）----
    public static String inpatientNo(int seedIndex) {
        return switch (seedIndex) {
            case 1 -> no("IP", DemoSeedTimes.today().minusDays(2), 1001);
            case 2 -> no("IP", DemoSeedTimes.today().minusDays(1), 1002);
            case 3 -> no("IP", DemoSeedTimes.today().minusDays(4), 1003);
            case 4 -> no("IP", DemoSeedTimes.today(), 1004);
            default -> throw new IllegalArgumentException("未知种子住院号序号: " + seedIndex);
        };
    }

    public static int inpatientSequence(int seedIndex) {
        return 1000 + seedIndex;
    }

    // ---- 入院申请号：日期段为提交相对日（草稿 3 以今日计）----
    public static String applicationNo(int seedIndex) {
        int daysAgo = switch (seedIndex) {
            case 1, 6 -> 2;
            case 5, 7 -> 1;
            case 8 -> 4;
            case 2, 3, 4 -> 0;
            default -> throw new IllegalArgumentException("未知种子申请号序号: " + seedIndex);
        };
        return no("ZYSQ", DemoSeedTimes.today().minusDays(daysAgo), 1000 + seedIndex);
    }

    // ---- 医嘱号：1 执行中 2 草稿 3 待校对 4 退回 5 停用（今日-2）6 完成（今日-1）
    //      7 取消 8 会诊 9 过敏待校对 10 安全用药（今日-1）----
    public static String orderNo(int seedIndex) {
        int daysAgo = switch (seedIndex) {
            case 5 -> 2;
            case 6, 10 -> 1;
            case 1, 2, 3, 4, 7, 8, 9 -> 0;
            default -> throw new IllegalArgumentException("未知种子医嘱号序号: " + seedIndex);
        };
        return no("ORD", DemoSeedTimes.today().minusDays(daysAgo), 1000 + seedIndex);
    }

    // ---- 危急值号：1 肺栓塞 2 血钾 3 肌钙蛋白 4 头颅CT（今日-2）----
    public static String criticalAlertNo(int seedIndex) {
        int daysAgo = seedIndex == 4 ? 2 : 0;
        if (seedIndex < 1 || seedIndex > 4) {
            throw new IllegalArgumentException("未知种子危急值号序号: " + seedIndex);
        }
        return no("CVA", DemoSeedTimes.today().minusDays(daysAgo), 1000 + seedIndex);
    }

    // ---- 病历号：流水按患者分组（11xx 历史门诊 / 12xx 张心远住院 / 13xx 孙降级 / 14xx 周过敏），
    //      日期段为病历日期（recordDate 相对日）----
    public static String emrNo(LocalDate recordDate, int sequence) {
        return no("EMR", recordDate, sequence);
    }
}
