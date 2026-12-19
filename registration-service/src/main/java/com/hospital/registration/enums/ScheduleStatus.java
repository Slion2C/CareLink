package com.hospital.registration.enums;

/**
 * 排班（号源）状态（DoctorSchedule.status）
 */
public enum ScheduleStatus {

    /** 草稿 */
    DRAFT,

    /** 已发布（上架，可约） */
    PUBLISHED,

    /** 已停诊（下架） */
    SUSPENDED,

    /** 已完成 */
    FINISHED
}
