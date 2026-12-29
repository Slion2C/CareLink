package com.carelink.inpatient.application.allergy;

import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.LocalInpatientAccessPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.stereotype.Service;

import java.util.Objects;

/** 本地住院访问依据判定（责任关系 + 护士病区级读），与 AllergyService 住院过敏读口径一致。 */
@Service
public class LocalInpatientAccess implements LocalInpatientAccessPort {

    private final InpatientEncounterRepository encounterRepository;
    private final StaffPort staffPort;

    public LocalInpatientAccess(InpatientEncounterRepository encounterRepository, StaffPort staffPort) {
        this.encounterRepository = encounterRepository;
        this.staffPort = staffPort;
    }

    @Override
    public boolean isResponsibleForEncounter(String patientId, String encounterId) {
        AuthenticatedActor actor = ActorContext.currentActor().orElse(null);
        Long pid = parseId(patientId);
        Long encId = parseId(encounterId);
        if (actor == null || pid == null || encId == null) {
            return false;
        }
        InpatientEncounterEntity encounter = encounterRepository.selectById(encId);
        if (encounter == null || !Objects.equals(encounter.getPatientId(), pid)) {
            return false;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return true;
        }
        // 护士病区级读：已落本地病区的患者过敏/基本信息回落本地判定（只读）
        if (encounter.getWardId() != null && ClinicalAccess.isNurseWardReader(actor)) {
            return true;
        }
        Long doctorId = ClinicalAccess.resolveDoctorId(actor, staffPort);
        if (doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                || doctorId.equals(encounter.getResidentDoctorId()))) {
            return true;
        }
        Long nurseId = ClinicalAccess.resolveNurseId(actor, staffPort);
        return nurseId != null && nurseId.equals(encounter.getPrimaryNurseId());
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
