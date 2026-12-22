package com.carelink.inpatient.infrastructure.security;

/**
 * v2.0 三组联合 8 角色：7 个住院/管理角色 + 患者自助角色 PATIENT。
 * ADMIN 与 PATIENT 严禁拥有临床签字权；CHIEF 负责三级查房终审与超上限加床二次审批。
 */
public enum RoleCode {
    RESIDENT,
    ATTENDING,
    CHIEF,
    NURSE,
    HEAD_NURSE,
    QC_OFFICER,
    ADMIN,
    PATIENT;

    public boolean canSignEmr() {
        return this == ATTENDING || this == CHIEF;
    }

    public boolean canApproveOverflowTemporaryBed() {
        return this == CHIEF;
    }

    public boolean canVerifyOrder() {
        return this == NURSE || this == HEAD_NURSE;
    }

    public boolean isAllergyReviewer() {
        return this == RESIDENT || this == ATTENDING || this == CHIEF;
    }

    /**
     * 是否为工作人员角色。PATIENT 仅可访问本人过敏自助接口，不能进入任何既有住院/配置/开放接口。
     */
    public boolean isStaff() {
        return this != PATIENT;
    }
}
