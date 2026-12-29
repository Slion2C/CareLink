package com.carelink.inpatient.application.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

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

    /**
     * 当前账号的医生档案（不带科室过滤）：COM-07 带 departmentId 查询时，
     * 医生不在该科室余组同样返回 404，与「没有医生档案」不可区分；
     * 档案存在性与启用状态必须无过滤核对，科室归属由调用方按业务规则判定。
     */
    default DoctorBrief requireActiveDoctorByUser(String userId) {
        DoctorIdentity identity;
        try {
            identity = getDoctorByUser(userId);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()
                || !"ACTIVE".equals(identity.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        DoctorBrief doctor;
        try {
            doctor = getDoctor(identity.doctorId(), null);
        } catch (DomainExceptions.ResourceNotFoundException ex) {
            throw new DomainExceptions.AccessDeniedForResourceException("当前账号没有可用的医生档案");
        }
        if (doctor == null || !"ACTIVE".equals(doctor.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未启用");
        }
        return doctor;
    }

    NurseBrief getNurse(String nurseId);

    PortPage<NurseBrief> listNurses(NurseSearchQuery query);

    NurseIdentity getNurseByUser(String userId);

    record PortPage<T>(List<T> items, int page, int size, long total) {
        public PortPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UserBrief(String userId, String realName, String status) {
    }

    /** 科室 status 文档为 ENABLED/DISABLED；宽容兼容旧值 ACTIVE。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record DepartmentBrief(
            String departmentId,
            String departmentCode,
            String departmentName,
            String parentId,
            String status
    ) {
        public boolean enabled() {
            return "ENABLED".equals(status) || "ACTIVE".equals(status);
        }
    }

    /**
     * 主科室字段文档为 isPrimary，沈组旧字段 primary 双兼容（反序列化任一即可，
     * 序列化仍输出 primary 保持沈组内部/前端契约不变）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record DoctorDepartment(
            String departmentId,
            String departmentName,
            @JsonProperty("primary") @JsonAlias("isPrimary") boolean primary,
            boolean outpatientEnabled
    ) {
        /** 兼容旧构造；未明确开通门诊时默认关闭。 */
        public DoctorDepartment(String departmentId, String departmentName, boolean primary) {
            this(departmentId, departmentName, primary, false);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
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
        /** 兼容精简构造（科室/角色回查场景）：无 specialty/tags/userId/employeeNo。 */
        public DoctorBrief(String doctorId, String doctorName, String title, String status,
                           List<DoctorDepartment> departments) {
            this(doctorId, doctorName, title, null, null, status, departments, null, null);
        }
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
        /** COM-08 分页钳制：page 至少 1，size 默认 20 且上限 100。 */
        public DoctorSearchQuery {
            page = page == null || page < 1 ? 1 : page;
            size = size == null || size < 1 ? 20 : Math.min(size, 100);
        }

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

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DoctorIdentity(
            String doctorId,
            String status,
            String userId,
            String doctorName,
            String departmentId,
            String departmentName
    ) {
        public DoctorIdentity(String doctorId, String status) {
            this(doctorId, status, null, null, null, null);
        }

        public DoctorIdentity(String userId, String doctorId, String doctorName,
                              String departmentId, String departmentName) {
            this(doctorId, "ACTIVE", userId, doctorName, departmentId, departmentName);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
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

    @JsonIgnoreProperties(ignoreUnknown = true)
    record NurseIdentity(String nurseId, String departmentId, String nurseType, String status) {
    }
}
