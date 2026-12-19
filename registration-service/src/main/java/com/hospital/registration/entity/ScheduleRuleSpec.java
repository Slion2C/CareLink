package com.hospital.registration.entity;

import com.hospital.registration.enums.Period;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * 排班规则结构化 JSON（ScheduleRule.ruleJson）
 *
 * <p>由自然语言规则解析得到，按周循环生成排班草稿。
 * dayOfWeek：1 = 周一 … 7 = 周日；period 取值与 {@link Period} 一致；
 * action 取值 {@code SUSPEND}、{@code ADJUST_QUOTA}。
 * JSON 中所有 ID 均使用字符串。</p>
 */
@Data
public class ScheduleRuleSpec implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 结构版本，当前为 "1" */
    private String version;

    /** 循环方式，如 WEEKLY */
    private String cycle;

    /** 生效期 */
    private Effective effective;

    /** 每周固定时段号源 */
    private List<Slot> slots;

    /** 例外日期（停诊 / 调整号量） */
    private List<ExceptionRule> exceptions;

    /** 生效期 */
    @Data
    public static class Effective implements Serializable {

        private static final long serialVersionUID = 1L;

        /** 开始日期（医院当地日期） */
        private LocalDate startDate;

        /** 结束日期，空表示长期有效 */
        private LocalDate endDate;
    }

    /** 每周固定时段号源 */
    @Data
    public static class Slot implements Serializable {

        private static final long serialVersionUID = 1L;

        /** 星期，1 = 周一 … 7 = 周日 */
        private Integer dayOfWeek;

        /** 时段 */
        private Period period;

        /** 时段开始时刻 */
        private LocalTime startTime;

        /** 时段结束时刻 */
        private LocalTime endTime;

        /** 号别 ID（JSON 中为字符串） */
        private String registrationLevelId;

        /** 号源数 */
        private Integer quota;
    }

    /** 例外日期 */
    @Data
    public static class ExceptionRule implements Serializable {

        private static final long serialVersionUID = 1L;

        /** 例外日期 */
        private LocalDate date;

        /** 时段 */
        private Period period;

        /** 动作：SUSPEND 停诊、ADJUST_QUOTA 调整号量 */
        private String action;

        /** 原因 */
        private String reason;
    }
}
