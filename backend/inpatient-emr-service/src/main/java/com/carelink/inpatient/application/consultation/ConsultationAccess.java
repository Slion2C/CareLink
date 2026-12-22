package com.carelink.inpatient.application.consultation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.DoctorAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

@Component
public class ConsultationAccess {

    private final OutpatientPort outpatientPort;
    private final StaffPort staffPort;
    private final InpatientEncounterMapper encounterMapper;
    private final DoctorAssignmentMapper assignmentMapper;
    private final WardMapper wardMapper;

    public ConsultationAccess(
            OutpatientPort outpatientPort,
            StaffPort staffPort,
            InpatientEncounterMapper encounterMapper,
            DoctorAssignmentMapper assignmentMapper,
            WardMapper wardMapper
    ) {
        this.outpatientPort = outpatientPort;
        this.staffPort = staffPort;
        this.encounterMapper = encounterMapper;
        this.assignmentMapper = assignmentMapper;
        this.wardMapper = wardMapper;
    }

    public void assertOutpatientTrackAllowed(AuthenticatedActor actor) {
        requireStaffActor(actor);
        WorkstationGuard.assertEmrCategoryAllowed(actor, ConsultationRules.OUTPATIENT);
    }

    public RegistrationSummary requireRegistration(String registrationId) {
        RegistrationSummary summary;
        try {
            summary = outpatientPort.getRegistrationSummary(registrationId, null);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw ex;
        }
        if (summary == null || summary.registrationId() == null || summary.registrationId().isBlank()) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在");
        }
        return summary;
    }

    public void assertRegistrationOpen(RegistrationSummary summary) {
        if (summary.status() != null && ConsultationRules.ENDED_REGISTRATION.contains(summary.status())) {
            throw new DomainExceptions.StateConflictException("挂号已结束，不能开始或修改问诊");
        }
    }

    public void assertOutpatientReader(AuthenticatedActor actor, RegistrationSummary summary) {
        requireStaffActor(actor);
        WorkstationGuard.assertEmrCategoryAllowed(actor, ConsultationRules.OUTPATIENT);
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        assertOutpatientDoctor(actor, summary);
    }

    public StaffPort.DoctorBrief assertOutpatientDoctor(AuthenticatedActor actor, RegistrationSummary summary) {
        requireStaffActor(actor);
        WorkstationGuard.assertEmrCategoryAllowed(actor, ConsultationRules.OUTPATIENT);
        StaffPort.DoctorBrief doctor = requireDoctor(actor, summary.departmentId());
        if (summary.doctorId() == null || summary.doctorId().isBlank()
                || !summary.doctorId().equals(doctor.doctorId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生不是该挂号单的接诊医生");
        }
        long departmentId = EmrIds.parse(summary.departmentId(), "挂号科室");
        if (!serves(doctor, departmentId)) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生与挂号科室不一致");
        }
        return doctor;
    }

    public InpatientEncounterEntity requireInpatient(AuthenticatedActor actor, long encounterId) {
        requireStaffActor(actor);
        WorkstationGuard.assertEmrCategoryAllowed(actor, ConsultationRules.INPATIENT);
        InpatientEncounterEntity encounter = encounterMapper.selectById(encounterId);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        if (ConsultationRules.CLOSED_ENCOUNTER.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("住院记录已取消或作废");
        }
        String wardCode = null;
        if (encounter.getWardId() != null) {
            WardEntity ward = wardMapper.selectById(encounter.getWardId());
            wardCode = ward == null ? null : ward.getWardCode();
        }
        ClinicalAccess.assertCanRead(
                actor,
                encounter.getAdmittingDepartmentId(),
                encounter.getWardId(),
                wardCode
        );
        return encounter;
    }

    public StaffPort.DoctorBrief assertResponsible(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        requireStaffActor(actor);
        String departmentId = encounter.getAdmittingDepartmentId() == null
                ? null
                : Long.toString(encounter.getAdmittingDepartmentId());
        StaffPort.DoctorBrief doctor = requireDoctor(actor, departmentId);
        long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
        if (Objects.equals(encounter.getAttendingDoctorId(), doctorId)) {
            return doctor;
        }
        Long active = assignmentMapper.selectCount(new LambdaQueryWrapper<DoctorAssignmentEntity>()
                .eq(DoctorAssignmentEntity::getEncounterId, encounter.getId())
                .eq(DoctorAssignmentEntity::getDoctorId, doctorId)
                .notIn(DoctorAssignmentEntity::getStatus, List.of("ENDED", "CANCELLED")));
        if (active == null || active == 0L) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生不是该住院记录的责任医生");
        }
        return doctor;
    }

    public StaffPort.DoctorBrief assertCanWrite(AuthenticatedActor actor, ConsultationRecordEntity row) {
        requireStaffActor(actor);
        if (row == null) {
            throw new DomainExceptions.ResourceNotFoundException("问诊记录不存在");
        }
        WorkstationGuard.assertEmrCategoryAllowed(actor, row.getEmrCategory());
        if (ConsultationRules.OUTPATIENT.equals(row.getEmrCategory())) {
            if (row.getRegistrationId() == null) {
                throw new DomainExceptions.StateConflictException("门诊问诊缺少挂号单");
            }
            RegistrationSummary summary = requireRegistration(Long.toString(row.getRegistrationId()));
            assertRegistrationOpen(summary);
            return assertOutpatientDoctor(actor, summary);
        }
        if (row.getEncounterId() == null) {
            throw new DomainExceptions.StateConflictException("住院问诊缺少住院记录");
        }
        InpatientEncounterEntity encounter = requireInpatient(actor, row.getEncounterId());
        return assertResponsible(actor, encounter);
    }

    public void assertGenerationVisible(AuthenticatedActor actor, Long registrationId, Long requestedBy) {
        requireStaffActor(actor);
        WorkstationGuard.assertEmrCategoryAllowed(actor, ConsultationRules.OUTPATIENT);
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if (!actor.hasRole(RoleCode.RESIDENT) && !actor.hasRole(RoleCode.ATTENDING) && !actor.hasRole(RoleCode.CHIEF)) {
            throw new DomainExceptions.AccessDeniedForResourceException("无权查看该门诊生成任务");
        }
        StaffPort.DoctorBrief doctor = requireDoctor(actor, null);
        if (requestedBy != null && doctor.doctorId().equals(Long.toString(requestedBy))) {
            return;
        }
        if (registrationId != null) {
            RegistrationSummary summary = requireRegistration(Long.toString(registrationId));
            if (summary.doctorId() != null && summary.doctorId().equals(doctor.doctorId())) {
                return;
            }
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权查看该门诊生成任务");
    }

    public StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, String departmentId) {
        requireStaffActor(actor);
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
            return staffPort.getDoctor(identity.doctorId(), departmentId);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
    }

    private static void requireStaffActor(AuthenticatedActor actor) {
        if (actor == null || !actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException("患者角色不能访问工作人员问诊接口");
        }
    }

    private static boolean serves(StaffPort.DoctorBrief doctor, long departmentId) {
        if (doctor.departments() == null) {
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
}
