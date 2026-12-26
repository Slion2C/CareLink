package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;

import java.util.Objects;

public final class ClinicalAccess {

    private static final String OUTPATIENT_DENIED = "无权导出或下载该门诊病历";

    private ClinicalAccess() {
    }

    public static void assertCanRead(AuthenticatedActor actor, Long departmentId, Long wardId, String wardCode) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者角色不能访问住院病历数据");
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if (departmentId != null && actor.departmentId() != null
                && Long.toString(departmentId).equals(actor.departmentId().trim())) {
            return;
        }
        if (wardId != null && actor.canAccessWard(Long.toString(wardId))) {
            return;
        }
        if (wardCode != null && actor.canAccessWard(wardCode)) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权访问该患者的住院数据");
    }

    /**
     * D-02 护士/护士长病区数据范围（写操作）：与既有读范围（assertCanRead）一致，
     * 目标病区命中其 wardIds（病区 ID 或编码任一）或病区所属科室与 actor 科室一致时放行；
     * 未配置病区范围（空集）不拦截，避免破坏未下发范围的演示/联调账号。主任/管理员/质控不受此限。
     */
    public static void assertNurseWardScope(
            AuthenticatedActor actor, Long wardId, String wardCode, Long wardDepartmentId) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        boolean nurse = actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE);
        if (!nurse || actor.hasRole(RoleCode.CHIEF)
                || actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if (actor.wardIds() == null || actor.wardIds().isEmpty() || wardId == null) {
            return;
        }
        if (actor.canAccessWard(Long.toString(wardId))
                || (wardCode != null && actor.canAccessWard(wardCode))) {
            return;
        }
        if (wardDepartmentId != null && actor.departmentId() != null
                && Long.toString(wardDepartmentId).equals(actor.departmentId().trim())) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权操作该病区的数据");
    }

    public static boolean outpatient(EmrRecordEntity record) {
        return record.getEncounterId() == null || EmrRules.OUTPATIENT.equals(record.getEmrCategory());
    }

    /**
     * 门诊只读：管理员与质控放行；医生须为作者或签名人，且科室、挂号归属一致。护士与其他医生拒绝。
     */
    public static void assertOutpatientRead(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            StaffPort staffPort,
            OutpatientPort outpatientPort
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException(OUTPATIENT_DENIED);
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE)
                || (!actor.hasRole(RoleCode.RESIDENT) && !actor.hasRole(RoleCode.ATTENDING) && !actor.hasRole(RoleCode.CHIEF))) {
            throw new DomainExceptions.AccessDeniedForResourceException(OUTPATIENT_DENIED);
        }
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId(), staffPort);
        long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
        boolean party = Objects.equals(record.getAuthorDoctorId(), doctorId) || Objects.equals(record.getSignedBy(), doctorId);
        if (!party || !sameDepartment(doctor, record.getDepartmentId()) || !registrationOwned(record, doctorId, outpatientPort)) {
            throw new DomainExceptions.AccessDeniedForResourceException(OUTPATIENT_DENIED);
        }
    }

    private static StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId, StaffPort staffPort) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(actor.userId());
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        try {
            return staffPort.getDoctor(identity.doctorId(), departmentId == null ? null : Long.toString(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    private static boolean sameDepartment(StaffPort.DoctorBrief doctor, Long departmentId) {
        if (departmentId == null || doctor.departments() == null) {
            return false;
        }
        String expected = Long.toString(departmentId);
        for (StaffPort.DoctorDepartment department : doctor.departments()) {
            if (department != null && expected.equals(department.departmentId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean registrationOwned(EmrRecordEntity record, long doctorId, OutpatientPort outpatientPort) {
        if (record.getRegistrationId() == null || record.getPatientId() == null) {
            return false;
        }
        try {
            RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                    EmrIds.text(record.getRegistrationId()), EmrIds.text(record.getPatientId()));
            if (summary == null || !Objects.equals(summary.patientId(), EmrIds.text(record.getPatientId()))) {
                return false;
            }
            if (record.getDepartmentId() != null
                    && summary.departmentId() != null
                    && !summary.departmentId().equals(EmrIds.text(record.getDepartmentId()))) {
                return false;
            }
            if (summary.doctorId() == null || summary.doctorId().isBlank()) {
                return true;
            }
            return summary.doctorId().equals(Long.toString(doctorId))
                    || Objects.equals(record.getAuthorDoctorId(), doctorId)
                    || Objects.equals(record.getSignedBy(), doctorId);
        } catch (RuntimeException ex) {
            return false;
        }
    }
}
