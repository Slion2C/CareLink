package com.carelink.inpatient.application.doctor;

import com.carelink.inpatient.application.doctor.DoctorModels.DoctorAssignment;
import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.DoctorAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import static com.carelink.inpatient.application.doctor.DoctorAssignmentTexts.*;

/** 医生目录与分配视图：医生启用校验、姓名解析、分配 DTO 转换与历史读数据范围断言。 */
@Component
class DoctorDirectorySupport {

    private static final Logger log = LoggerFactory.getLogger(DoctorDirectorySupport.class);

    private final StaffPort staffPort;

    DoctorDirectorySupport(StaffPort staffPort) {
        this.staffPort = staffPort;
    }

    /** 历史列表数据范围断言：病区/科室/责任人（ADMIN/QC 放行），与住院/医嘱读口径一致。 */
    void assertHistoryAccess(AuthenticatedActor actor, InpatientEncounterEntity encounter, String wardCode) {
        ClinicalAccess.assertEncounterRead(
                actor, encounter, wardCode, staffPort, "无权查看该住院记录的医生分配");
    }

    /** 事务外预查：医生 ACTIVE 且属于目标科室（与指派内校验同口径），返回简报供事务内复核与查名。 */
    StaffPort.DoctorBrief requireActiveDoctorInDepartment(long doctorId, Long departmentId) {
        StaffPort.DoctorBrief doctor;
        try {
            doctor = staffPort.getDoctor(text(doctorId), text(departmentId));
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            // 本地科室主数据与余组未对齐时带科室查会 404，回落不带科室核对档案与启用状态。
            doctor = staffPort.getDoctor(text(doctorId), null);
        }
        if (doctor == null || !"ACTIVE".equals(doctor.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        return doctor;
    }

    StaffPort.DoctorIdentity requireActiveDoctor(String userId) {
        StaffPort.DoctorIdentity identity;
        try {
            identity = staffPort.getDoctorByUser(userId);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        return identity;
    }

    DoctorAssignment toAssignment(DoctorAssignmentEntity entity) {
        return toAssignment(entity, doctorName(entity.getDoctorId()));
    }

    DoctorAssignment toAssignment(DoctorAssignmentEntity entity, String name) {
        return new DoctorAssignment(
                text(entity.getId()),
                text(entity.getEncounterId()),
                text(entity.getDoctorId()),
                name,
                entity.getRole(),
                entity.getStatus(),
                entity.getSource(),
                text(entity.getAssignedBy()),
                utc(entity.getAssignedAt()),
                utc(entity.getEndedAt()),
                entity.getVersion() == null ? 0 : entity.getVersion(),
                entity.getReason(),
                text(entity.getConfirmedBy()),
                utc(entity.getConfirmedAt()),
                text(entity.getRejectedBy()),
                utc(entity.getRejectedAt()),
                entity.getRejectReason()
        );
    }

    Map<String, String> doctorNames(List<DoctorAssignmentEntity> rows) {
        List<String> ids = new ArrayList<>();
        for (DoctorAssignmentEntity row : rows) {
            String id = text(row.getDoctorId());
            if (id != null && !ids.contains(id)) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new HashMap<>();
        try {
            for (int offset = 0; offset < ids.size(); offset += 100) {
                List<String> chunk = ids.subList(offset, Math.min(offset + 100, ids.size()));
                StaffPort.PortPage<StaffPort.DoctorBrief> page = staffPort.searchDoctors(
                        new StaffPort.DoctorSearchQuery(List.copyOf(chunk), null, null, 1, chunk.size()));
                if (page == null || page.items() == null) {
                    continue;
                }
                for (StaffPort.DoctorBrief doctor : page.items()) {
                    if (doctor != null && doctor.doctorId() != null) {
                        names.put(doctor.doctorId(), doctor.doctorName());
                    }
                }
            }
        } catch (DomainExceptions.ExternalServiceException ex) {
            log.warn("医生姓名批量查询失败，历史列表保留空姓名: {}", ex.getMessage());
            return Map.of();
        }
        return names;
    }

    private String doctorName(Long doctorId) {
        if (doctorId == null) {
            return null;
        }
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(text(doctorId), null);
            return doctor == null ? null : doctor.doctorName();
        } catch (DomainExceptions.ResourceNotFoundException | DomainExceptions.AccessDeniedForResourceException ex) {
            return null;
        }
    }
}
