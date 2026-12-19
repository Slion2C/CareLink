package com.hospital.registration.enums;

/**
 * 候补 / 加号申请状态（RegistrationWaitlist.status）
 */
public enum WaitlistStatus {

    /** 排队中 */
    QUEUING,

    /** 已通知待确认（对应 1 个预留号源） */
    NOTIFIED,

    /** 已转预约 */
    CONVERTED,

    /** 已取消 */
    CANCELLED,

    /** 已过期 */
    EXPIRED,

    /** 已拒绝（加号申请） */
    REJECTED
}
