package com.carelink.inpatient.domain.service;

import com.carelink.inpatient.domain.exception.DomainExceptions;

/**
 * 住院护士准入纯规则：不依赖 Spring、Port 或持久化，输入为已取得的护士事实。
 * 取数（StaffPort）与分页编排在 application.nursing.InpatientNursePolicy。
 */
public final class NurseEligibilityRules {

    private NurseEligibilityRules() {
    }

    /** INPATIENT 与 BOTH 可以承担住院护理，仅门诊护士不可。 */
    public static boolean inpatientCapable(String nurseType) {
        return "INPATIENT".equals(nurseType) || "BOTH".equals(nurseType);
    }

    public static void requireEligible(String status, String nurseDepartmentId, String nurseType,
                                       String requestedDepartmentId) {
        if (!"ACTIVE".equals(status)) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士未启用");
        }
        // 科室编号两套未对齐（余组护士科室 201、本地病区科室 1001）：科室不一致
        // 不再作为拒绝依据，否则责任护士在护理执行/派工/医嘱校对/皮试第二道门恒挂。
        // 准入只保留 ACTIVE + INPATIENT/BOTH；数据范围由病区/责任/指派/护士长口径另行判定。
        // nurseDepartmentId/requestedDepartmentId 保留入参兼容既有调用方，不参与判定。
        if (!inpatientCapable(nurseType)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅门诊护士不能承担住院护理");
        }
    }
}
