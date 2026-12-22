package com.carelink.inpatient.infrastructure.security;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.util.Set;

/**
 * 双轨共享资源的实体级工作站守卫。actor 或 workstation 缺省时保持向下兼容，直接放行。
 */
public final class WorkstationGuard {

    private static final String CATEGORY_INPATIENT = "INPATIENT";
    private static final String CATEGORY_OUTPATIENT = "OUTPATIENT";
    private static final String PURPOSE_INPATIENT = "INPATIENT";
    private static final String PURPOSE_INPATIENT_APPLICATION = "INPATIENT_APPLICATION";
    private static final String PURPOSE_INPATIENT_RECORD = "INPATIENT_RECORD";
    private static final String PURPOSE_NURSING = "NURSING";
    private static final String PURPOSE_OUTPATIENT = "OUTPATIENT";
    private static final Set<String> INPATIENT_PURPOSES = Set.of(
            PURPOSE_INPATIENT,
            PURPOSE_INPATIENT_APPLICATION,
            PURPOSE_INPATIENT_RECORD,
            PURPOSE_NURSING
    );

    private WorkstationGuard() {
    }

    public static void assertEmrCategoryAllowed(AuthenticatedActor actor, String emrCategory) {
        if (actor == null || actor.workstation() == null) {
            return;
        }
        if (actor.isOutpatientWorkstation()) {
            if (!CATEGORY_OUTPATIENT.equals(emrCategory)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前为门诊医生工作站会话，禁止访问住院病历");
            }
            return;
        }
        if (actor.isInpatientWorkstation()) {
            if (!CATEGORY_INPATIENT.equals(emrCategory)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前为住院工作站会话，禁止访问门诊病历");
            }
        }
    }

    public static void assertAllergyPurposeAllowed(AuthenticatedActor actor, String purpose) {
        if (actor == null || actor.workstation() == null) {
            return;
        }
        String normalized = purpose == null ? "" : purpose.trim();
        if (actor.isOutpatientWorkstation()) {
            if (!PURPOSE_OUTPATIENT.equals(normalized)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前为门诊医生工作站会话，仅允许查询门诊过敏史用途");
            }
            return;
        }
        if (actor.isInpatientWorkstation()) {
            if (!INPATIENT_PURPOSES.contains(normalized)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前为住院工作站会话，禁止使用门诊过敏史用途");
            }
        }
    }

    public static void assertOutpatientArchiveToolAllowed(
            AuthenticatedActor actor,
            String encounterId,
            String emrCategory
    ) {
        if (actor == null || actor.workstation() == null) {
            return;
        }
        if (actor.isOutpatientWorkstation()) {
            if (encounterId != null && !encounterId.isBlank()) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前为门诊医生工作站会话，禁止在病历归档工具中传入住院编号");
            }
            if (emrCategory != null && !CATEGORY_OUTPATIENT.equals(emrCategory)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前为门诊医生工作站会话，禁止操作住院病历归档");
            }
            return;
        }
        if (actor.isInpatientWorkstation()) {
            if (emrCategory != null && !CATEGORY_INPATIENT.equals(emrCategory)) {
                throw new DomainExceptions.AccessDeniedForResourceException(
                        "当前为住院工作站会话，禁止操作门诊病历归档");
            }
        }
    }
}
