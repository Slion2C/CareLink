package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;

import java.util.Collection;
import java.util.Objects;

public final class ClinicalAccess {

    private static final String OUTPATIENT_DENIED = "无权导出或下载该门诊病历";

    private ClinicalAccess() {
    }

    public static void assertCanRead(AuthenticatedActor actor, Long departmentId, Long wardId, String wardCode) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (!canReadWard(actor, departmentId, wardId, wardCode)) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    actor.isStaff() ? "无权访问该患者的住院数据" : "患者角色不能访问住院病历数据");
        }
    }

    /** 病区/科室读范围判定（列表过滤用）：ADMIN/QC 放行，科室一致或病区命中放行，其余拒绝。 */
    public static boolean canReadWard(
            AuthenticatedActor actor, Long departmentId, Long wardId, String wardCode) {
        if (actor == null || !actor.isStaff()) {
            return false;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if (departmentId != null && actor.departmentId() != null
                && Long.toString(departmentId).equals(actor.departmentId().trim())) {
            return true;
        }
        if (wardId != null && actor.canAccessWard(Long.toString(wardId))) {
            return true;
        }
        return wardCode != null && actor.canAccessWard(wardCode);
    }

    /**
     * 核心读接口（病历/医嘱/住院）数据范围：与费用模块病区口径一致并叠加责任范围，
     * 避免责任医生/护士未下发 wardIds 时被误伤。放行任一：管理员/质控（合法跨病区，
     * 与费用/病历归档/AI 模块一致）；病区 ID 或编码命中 wardIds；收治科室与登录科室
     * 一致（assertCanRead 既有口径）；本人为责任主治/住院医师（doctorId）或责任护士
     * （nurseId）。doctorId/nurseId 由调用方按需解析，未解析传 null 时只按病区/科室判。
     */
    public static boolean canReadEncounter(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            Long doctorId,
            Long nurseId
    ) {
        if (actor == null || encounter == null || !actor.isStaff()) {
            return false;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if (doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                || doctorId.equals(encounter.getResidentDoctorId()))) {
            return true;
        }
        if (nurseId != null && nurseId.equals(encounter.getPrimaryNurseId())) {
            return true;
        }
        if (encounter.getAdmittingDepartmentId() != null && actor.departmentId() != null
                && Long.toString(encounter.getAdmittingDepartmentId()).equals(actor.departmentId().trim())) {
            return true;
        }
        if (encounter.getWardId() != null && actor.canAccessWard(Long.toString(encounter.getWardId()))) {
            return true;
        }
        return wardCode != null && actor.canAccessWard(wardCode);
    }

    public static void assertEncounterRead(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            Long doctorId,
            Long nurseId,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (!canReadEncounter(actor, encounter, wardCode, doctorId, nurseId)) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
    }

    /**
     * 入院申请读范围：管理员/质控放行；申请医生本人（doctorId）放行；拟收治科室或
     * 申请科室与登录科室一致放行；护士长等按病区授权时，其病区所属科室集合
     * （wardDepartmentIds）命中拟收治科室放行。均不命中拒绝跨科室读取申请单。
     */
    public static boolean canReadApplication(
            AuthenticatedActor actor,
            InpatientApplicationEntity application,
            Long doctorId,
            Collection<Long> wardDepartmentIds
    ) {
        if (actor == null || application == null || !actor.isStaff()) {
            return false;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if (doctorId != null && doctorId.equals(application.getApplicantDoctorId())) {
            return true;
        }
        String departmentId = actor.departmentId() == null ? null : actor.departmentId().trim();
        if (departmentId != null && !departmentId.isEmpty()
                && (departmentId.equals(text(application.getTargetDepartmentId()))
                || departmentId.equals(text(application.getApplicantDepartmentId())))) {
            return true;
        }
        return wardDepartmentIds != null
                && application.getTargetDepartmentId() != null
                && wardDepartmentIds.contains(application.getTargetDepartmentId());
    }

    public static void assertApplicationRead(
            AuthenticatedActor actor,
            InpatientApplicationEntity application,
            Long doctorId,
            Collection<Long> wardDepartmentIds,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (!canReadApplication(actor, application, doctorId, wardDepartmentIds)) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
    }

    private static String text(Long value) {
        return value == null ? null : Long.toString(value);
    }

    /**
     * 住院读范围断言（懒解析责任人）：病区/科室/管理员质控已命中时不调用 StaffPort；
     * 未命中才解析医生/护士档案核对责任关系，避免高频读接口无谓 Feign。
     */
    public static void assertEncounterRead(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            StaffPort staffPort,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (canReadEncounter(actor, encounter, wardCode, null, null)) {
            return;
        }
        Long doctorId = resolveDoctorId(actor, staffPort);
        Long nurseId = doctorId == null ? resolveNurseId(actor, staffPort) : null;
        if (!canReadEncounter(actor, encounter, wardCode, doctorId, nurseId)) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
    }

    /** 当前登录人的医生编号；非医生角色或档案不可用返回 null（不抛错，交由范围判定拒绝）。 */
    public static Long resolveDoctorId(AuthenticatedActor actor, StaffPort staffPort) {
        if (actor == null || staffPort == null
                || actor.roles().stream().noneMatch(RoleCode::isClinicalDoctor)) {
            return null;
        }
        try {
            StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(actor.userId());
            if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()) {
                return null;
            }
            return Long.valueOf(identity.doctorId().trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** 当前登录人的护士编号；非护士角色或档案不可用返回 null。 */
    public static Long resolveNurseId(AuthenticatedActor actor, StaffPort staffPort) {
        if (actor == null || staffPort == null
                || (!actor.hasRole(RoleCode.NURSE) && !actor.hasRole(RoleCode.HEAD_NURSE))) {
            return null;
        }
        try {
            StaffPort.NurseIdentity identity = staffPort.getNurseByUser(actor.userId());
            if (identity == null || identity.nurseId() == null || identity.nurseId().isBlank()) {
                return null;
            }
            return Long.valueOf(identity.nurseId().trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * D-02 护士/护士长病区数据范围（写操作）：与既有读范围（assertCanRead）一致，
     * 目标病区命中其 wardIds（病区 ID 或编码任一）或病区所属科室与 actor 科室一致时放行；
     * wardIds 为空 fail-closed：不再视为不限范围，仅科室命中可放行，两者皆不命中拒绝。
     * 目标病区未知（wardId=null）时同样只认科室命中。主任/管理员/质控不受此限。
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
        if (wardId != null && (actor.canAccessWard(Long.toString(wardId))
                || (wardCode != null && actor.canAccessWard(wardCode)))) {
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
        assertOutpatientRead(actor, record, staffPort, outpatientPort, OUTPATIENT_DENIED, false);
    }

    /**
     * 门诊病历正文/版本读范围：与导出同口径（作者或签名人 + 科室 + 挂号归属，
     * 管理员/质控放行），但门诊接诊的纯 DOCTOR 作者是合法读者，不误伤。
     */
    public static void assertOutpatientRecordRead(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            StaffPort staffPort,
            OutpatientPort outpatientPort
    ) {
        assertOutpatientRead(actor, record, staffPort, outpatientPort, "无权查看该门诊病历", true);
    }

    private static void assertOutpatientRead(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            StaffPort staffPort,
            OutpatientPort outpatientPort,
            String deniedMessage,
            boolean allowBaseDoctor
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException(deniedMessage);
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        boolean clinicalDoctor = actor.hasRole(RoleCode.RESIDENT) || actor.hasRole(RoleCode.ATTENDING)
                || actor.hasRole(RoleCode.CHIEF) || (allowBaseDoctor && actor.hasRole(RoleCode.DOCTOR));
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE) || !clinicalDoctor) {
            throw new DomainExceptions.AccessDeniedForResourceException(deniedMessage);
        }
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId(), staffPort);
        long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
        boolean party = Objects.equals(record.getAuthorDoctorId(), doctorId) || Objects.equals(record.getSignedBy(), doctorId);
        if (!party || !sameDepartment(doctor, record.getDepartmentId()) || !registrationOwned(record, doctorId, outpatientPort)) {
            throw new DomainExceptions.AccessDeniedForResourceException(deniedMessage);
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
