package com.carelink.inpatient.infrastructure.integration.port;

import java.util.List;

/**
 * 账号、科室与医护防腐层，对接 COM-01、COM-05～09、COM-14～16。
 * userId、doctorId、nurseId 不得混用。住院护士筛选使用 nurseType=INPATIENT，结果包含 BOTH。
 */
public interface StaffPort {

    UserBrief getUser(String userId);

    List<DepartmentBrief> listDepartments(Boolean enabled, String keyword);

    DepartmentBrief getDepartment(String departmentId);

    DoctorBrief getDoctor(String doctorId, String departmentId);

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

    record DoctorDepartment(String departmentId, String departmentName, boolean primary) {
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
            Integer page,
            Integer size
    ) {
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
