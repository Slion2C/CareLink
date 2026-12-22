package com.carelink.inpatient.infrastructure.security;

/**
 * 三组联合 11 个预置角色。DOCTOR 为基础临床医生角色，RESIDENT/ATTENDING/CHIEF 为住院职级；
 * EXAM_DOCTOR 与 PHARMACIST 分别为检查检验、药房岗位，本身不授予门诊接诊、开方或临床签字权。
 * ADMIN 与 PATIENT 严禁拥有临床签字权；CHIEF 负责三级查房终审与超上限加床二次审批。
 */
public enum RoleCode {
    DOCTOR,
    EXAM_DOCTOR,
    PHARMACIST,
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
        return isClinicalDoctor();
    }

    /** 基础临床医生或住院职级角色；检查医生、药师不因此获得临床诊疗权限。 */
    public boolean isClinicalDoctor() {
        return this == DOCTOR || this == RESIDENT || this == ATTENDING || this == CHIEF;
    }

    /**
     * 门诊工作站本地角色门禁。职级角色仅为既有演示账号兼容，实际接诊资格仍须由
     * COM-07 以 outpatientOnly=true 按挂号科室严格校验（余组侧要求有效 DOCTOR）。
     */
    public boolean isOutpatientClinicalRole() {
        return isClinicalDoctor();
    }

    /**
     * 是否为工作人员角色。PATIENT 仅可访问本人过敏自助接口，不能进入任何既有住院/配置/开放接口。
     */
    public boolean isStaff() {
        return this != PATIENT;
    }
}
