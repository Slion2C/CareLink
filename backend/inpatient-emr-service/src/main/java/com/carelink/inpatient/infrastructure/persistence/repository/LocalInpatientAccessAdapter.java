package com.carelink.inpatient.infrastructure.persistence.repository;

import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.LocalInpatientAccessPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 本地住院访问依据判定适配器（授权病区 + 责任关系 + 护士病区级读），实现 LocalInpatientAccessPort。 */
@Component
public class LocalInpatientAccessAdapter implements LocalInpatientAccessPort {

    private final InpatientEncounterRepository encounterRepository;
    private final StaffPort staffPort;
    private final InpatientApplicationMapper applicationMapper;
    private final WardRepository wardRepository;

    @Autowired
    public LocalInpatientAccessAdapter(
            InpatientEncounterRepository encounterRepository,
            StaffPort staffPort,
            @Autowired(required = false) InpatientApplicationMapper applicationMapper,
            @Autowired(required = false) WardRepository wardRepository
    ) {
        this.encounterRepository = encounterRepository;
        this.staffPort = staffPort;
        this.applicationMapper = applicationMapper;
        this.wardRepository = wardRepository;
    }

    public LocalInpatientAccessAdapter(InpatientEncounterRepository encounterRepository, StaffPort staffPort) {
        this(encounterRepository, staffPort, null, null);
    }

    @Override
    public boolean isResponsibleForEncounter(String patientId, String encounterId) {
        AuthenticatedActor actor = ActorContext.currentActor().orElse(null);
        Long pid = parseId(patientId);
        Long encId = parseId(encounterId);
        if (actor == null || !actor.isStaff() || actor.isOutpatientWorkstation() || pid == null || encId == null) {
            return false;
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(encId);
        if (encounter == null || !Objects.equals(encounter.getPatientId(), pid)) {
            return false;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        if (encounter.getWardId() != null && canReadEncounterWard(actor, encounter.getWardId())) {
            return true;
        }
        Long doctorId = resolveDoctorId(actor);
        if (doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                || doctorId.equals(encounter.getResidentDoctorId()))) {
            return true;
        }
        Long nurseId = resolveNurseId(actor);
        return nurseId != null && nurseId.equals(encounter.getPrimaryNurseId());
    }

    @Override
    public boolean canAccessApplication(String patientId, String applicationId) {
        AuthenticatedActor actor = ActorContext.currentActor().orElse(null);
        Long pid = parseId(patientId);
        Long appId = parseId(applicationId);
        if (actor == null || !actor.isStaff() || actor.isOutpatientWorkstation()
                || pid == null || appId == null || applicationMapper == null) {
            return false;
        }
        InpatientApplicationEntity app = applicationMapper.selectById(appId);
        if (app == null || !Objects.equals(app.getPatientId(), pid)) {
            return false;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        String dept = actor.departmentId() == null ? "" : actor.departmentId().trim();
        if (!dept.isEmpty() && (matchesId(dept, app.getTargetDepartmentId())
                || matchesId(dept, app.getApplicantDepartmentId()))) {
            return true;
        }
        if (actor.isNurseWardReader()) {
            return true;
        }
        if (wardRepository != null && app.getTargetDepartmentId() != null && !actor.wardIds().isEmpty()) {
            for (WardEntity ward : wardRepository.selectList(null)) {
                if (ward != null && Objects.equals(ward.getDepartmentId(), app.getTargetDepartmentId())
                        && canReadWardEntity(actor, ward)) {
                    return true;
                }
            }
        }
        Long actorUserId = parseId(actor.userId());
        if (actorUserId != null && (actorUserId.equals(app.getCreatedBy())
                || actorUserId.equals(app.getApplicantDoctorId()))) {
            return true;
        }
        Long doctorId = resolveDoctorId(actor);
        return doctorId != null && doctorId.equals(app.getApplicantDoctorId());
    }

    private boolean canReadEncounterWard(AuthenticatedActor actor, Long wardId) {
        if (actor.canAccessWard(Long.toString(wardId)) || actor.isNurseWardReader()) {
            return true;
        }
        if (wardRepository != null) {
            WardEntity ward = wardRepository.selectById(wardId);
            if (ward != null && ward.getWardCode() != null && actor.canAccessWard(ward.getWardCode())) {
                return true;
            }
        }
        return false;
    }

    private Long resolveDoctorId(AuthenticatedActor actor) {
        if (staffPort == null || actor == null || actor.userId() == null || actor.userId().isBlank()) {
            return null;
        }
        boolean hasDoctorRole = actor.hasRole(RoleCode.DOCTOR) || actor.hasRole(RoleCode.RESIDENT)
                || actor.hasRole(RoleCode.ATTENDING) || actor.hasRole(RoleCode.CHIEF);
        if (!hasDoctorRole) {
            return null;
        }
        try {
            StaffPort.DoctorIdentity id = staffPort.getDoctorByUser(actor.userId());
            return id == null || !"ACTIVE".equals(id.status()) ? null : parseId(id.doctorId());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private Long resolveNurseId(AuthenticatedActor actor) {
        if (staffPort == null || actor == null || actor.userId() == null || actor.userId().isBlank()) {
            return null;
        }
        if (!actor.hasRole(RoleCode.NURSE) && !actor.hasRole(RoleCode.HEAD_NURSE)) {
            return null;
        }
        try {
            StaffPort.NurseIdentity id = staffPort.getNurseByUser(actor.userId());
            return id == null || !"ACTIVE".equals(id.status()) ? null : parseId(id.nurseId());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean canReadWardEntity(AuthenticatedActor actor, WardEntity ward) {
        return (ward.getId() != null && actor.canAccessWard(Long.toString(ward.getId())))
                || (ward.getWardCode() != null && actor.canAccessWard(ward.getWardCode()));
    }

    private static boolean matchesId(String text, Long value) {
        return value != null && text.equals(Long.toString(value));
    }

    private static Long parseId(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(text.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
