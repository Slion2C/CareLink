package com.carelink.inpatient.infrastructure.security;

/**
 * v1.1/v1.3 冻结的 7 个独立住院域 RBAC 角色。
 * ADMIN 严禁拥有临床签字权；CHIEF 负责三级查房终审与超上限加床二次审批。
 */
public enum RoleCode {
    RESIDENT,
    ATTENDING,
    CHIEF,
    NURSE,
    HEAD_NURSE,
    QC_OFFICER,
    ADMIN;

    public boolean canSignEmr() {
        return this == ATTENDING || this == CHIEF;
    }

    public boolean canApproveOverflowTemporaryBed() {
        return this == CHIEF;
    }

    public boolean canVerifyOrder() {
        return this == NURSE || this == HEAD_NURSE;
    }
}
