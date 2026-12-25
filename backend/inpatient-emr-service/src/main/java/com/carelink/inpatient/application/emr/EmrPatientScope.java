package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 医生患者范围统一口径（病历盒子 / 新建病历 / 助手共用）：本人管辖（主治或住院医师）
 * ∪ 本科室在院。本科室取登录上下文科室与医生档案主科室，不放大到全部授权科室，
 * 避免兼岗医生看到其他科室患者；跨科室且非管辖仍拒绝。
 */
final class EmrPatientScope {

    private EmrPatientScope() {
    }

    static Set<Long> departmentIds(AuthenticatedActor actor, Long doctorId, StaffPort staffPort) {
        Set<Long> ids = new LinkedHashSet<>();
        addId(ids, actor == null ? null : actor.departmentId());
        if (doctorId != null && staffPort != null) {
            try {
                StaffPort.DoctorBrief doctor = staffPort.getDoctor(Long.toString(doctorId), null);
                if (doctor != null && doctor.departments() != null) {
                    for (StaffPort.DoctorDepartment department : doctor.departments()) {
                        if (department != null && department.primary()) {
                            addId(ids, department.departmentId());
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // 医生档案查询失败时只保留登录上下文科室，不放大范围
            }
        }
        return Set.copyOf(ids);
    }

    static boolean doctorCanAccess(
            AuthenticatedActor actor,
            Long doctorId,
            InpatientEncounterEntity encounter,
            StaffPort staffPort
    ) {
        if (encounter == null || doctorId == null) {
            return false;
        }
        if (Objects.equals(encounter.getAttendingDoctorId(), doctorId)
                || Objects.equals(encounter.getResidentDoctorId(), doctorId)) {
            return true;
        }
        Long departmentId = encounter.getAdmittingDepartmentId();
        return departmentId != null
                && departmentIds(actor, doctorId, staffPort).contains(departmentId);
    }

    private static void addId(Set<Long> ids, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            ids.add(Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            // 非数字科室编码不参与 encounter 科室匹配
        }
    }
}
