package com.carelink.inpatient.infrastructure.integration.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.util.List;

/**
 * 账号、科室与医护防腐层，对接 COM-01、COM-05～09、COM-14～16。
 * userId、doctorId、nurseId 不得混用。住院护士筛选使用 nurseType=INPATIENT，结果包含 BOTH。
 * 医生查询支持 roleCode（DOCTOR/EXAM_DOCTOR/PHARMACIST）与 outpatientOnly 分科室门诊资格过滤。
 */
public interface StaffPort {

    UserBrief getUser(String userId);

    List<DepartmentBrief> listDepartments(Boolean enabled, String keyword);

    DepartmentBrief getDepartment(String departmentId);

    /** COM-07：按实际科室、账号角色与门诊资格查询；不匹配时由余组返回 404。 */
    DoctorBrief getDoctor(String doctorId, String departmentId, String roleCode, Boolean outpatientOnly);

    /** 兼容既有住院/人员信息查询：不限制角色与门诊资格。 */
    default DoctorBrief getDoctor(String doctorId, String departmentId) {
        return getDoctor(doctorId, departmentId, null, null);
    }

    /**
     * 门诊接诊资格校验：必须具备有效 DOCTOR 且挂号科室 outpatient_enabled=1。
     * 即使远端忽略过滤参数，也复核返回的科室开关，避免越权放行。
     */
    default DoctorBrief requireOutpatientDoctor(String doctorId, String departmentId) {
        DoctorBrief doctor;
        try {
            doctor = getDoctor(doctorId, departmentId, "DOCTOR", true);
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生在该科室没有门诊接诊资格");
        }
        if (doctor == null || doctor.departments() == null || doctor.departments().stream()
                .noneMatch(department -> department != null
                        && departmentId != null
                        && departmentId.equals(department.departmentId())
                        && department.outpatientEnabled())) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生在该科室没有门诊接诊资格");
        }
        return doctor;
    }

    /** 至少在一个科室具备门诊资格（候诊队列/叫下一位等无挂号科室上下文时使用）。 */
    default DoctorBrief requireAnyOutpatientDoctor(String doctorId) {
        DoctorBrief doctor;
        try {
            doctor = getDoctor(doctorId, null, "DOCTOR", true);
        } catch (DomainExceptions.ResourceNotFoundException
                 | DomainExceptions.AccessDeniedForResourceException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生没有门诊接诊资格");
        }
        if (doctor == null || doctor.departments() == null || doctor.departments().stream()
                .noneMatch(department -> department != null && department.outpatientEnabled())) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前医生没有门诊接诊资格");
        }
        return doctor;
    }

    PortPage<DoctorBrief> searchDoctors(DoctorSearchQuery query);

    DoctorIdentity getDoctorByUser(String userId);

    NurseBrief getNurse(String nurseId);

    PortPage<NurseBrief> listNurses(NurseSearchQuery query);

    NurseIdentity getNurseByUser(String userId);

    record PortPage<T>(List<T> items, int page, int size, long total) {
        public PortPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    record UserBrief(String userId, String realName, String status) {
    }

    record DepartmentBrief(
            String departmentId,
            String departmentCode,
            String departmentName,
            String parentId,
            String status
    ) {
    }

    record DoctorDepartment(
            String departmentId,
            String departmentName,
            boolean primary,
            boolean outpatientEnabled
    ) {
        /** 兼容旧构造；未明确开通门诊时默认关闭。 */
        public DoctorDepartment(String departmentId, String departmentName, boolean primary) {
            this(departmentId, departmentName, primary, false);
        }
    }

    record DoctorBrief(
            String doctorId,
            String doctorName,
            String title,
            String specialty,
            List<String> specialtyTags,
            String status,
            List<DoctorDepartment> departments,
            String userId,
            String employeeNo
    ) {
    }

    record DoctorSearchQuery(
            List<String> doctorIds,
            List<String> departmentIds,
            Boolean enabled,
            String roleCode,
            Boolean outpatientOnly,
            Integer page,
            Integer size
    ) {
        /** 兼容既有住院候选/人员查询构造。 */
        public DoctorSearchQuery(
                List<String> doctorIds,
                List<String> departmentIds,
                Boolean enabled,
                Integer page,
                Integer size
        ) {
            this(doctorIds, departmentIds, enabled, null, null, page, size);
        }
    }

    record DoctorIdentity(String doctorId, String status) {
    }

    record NurseBrief(
            String nurseId,
            String userId,
            String employeeNo,
            String nurseName,
            String departmentId,
            String departmentName,
            String nurseType,
            String title,
            String status
    ) {
    }

    record NurseSearchQuery(
            String departmentId,
            String nurseType,
            String status,
            Integer page,
            Integer size
    ) {
    }

    record NurseIdentity(String nurseId, String departmentId, String nurseType, String status) {
    }
}
