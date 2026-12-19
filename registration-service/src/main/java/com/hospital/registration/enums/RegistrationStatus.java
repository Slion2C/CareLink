package com.hospital.registration.enums;

/**
 * 挂号单状态（RegistrationOrder.status）
 */
public enum RegistrationStatus {

    /** 待支付 */
    PENDING_PAYMENT,

    /** 已预约 */
    RESERVED,

    /** 已取号 / 已签到 */
    CHECKED_IN,

    /** 已就诊 */
    VISITED,

    /** 已取消 */
    CANCELLED,

    /** 支付超时过期 */
    EXPIRED,

    /** 爽约 */
    NO_SHOW,

    /** 停诊取消 */
    SUSPENDED_CANCELLED
}
