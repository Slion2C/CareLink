package com.carelink.inpatient.application.port;

/**
 * 本地住院责任关系端口：过敏史为沈组主域，余组患者主数据未同步本地住院患者时
 * verify-access 返回拒绝，责任医生/护士与管理员/质控仍可凭本地住院记录读过敏史。
 */
public interface LocalInpatientAccessPort {

    boolean isResponsibleForEncounter(String patientId, String encounterId);

    default boolean canAccessApplication(String patientId, String applicationId) {
        return false;
    }
}
