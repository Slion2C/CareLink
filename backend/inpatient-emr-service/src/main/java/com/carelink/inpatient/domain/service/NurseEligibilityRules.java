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
        if (requestedDepartmentId != null && !requestedDepartmentId.isBlank()
                && !requestedDepartmentId.equals(nurseDepartmentId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士不属于该科室");
        }
        if (!inpatientCapable(nurseType)) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅门诊护士不能承担住院护理");
        }
    }
}
