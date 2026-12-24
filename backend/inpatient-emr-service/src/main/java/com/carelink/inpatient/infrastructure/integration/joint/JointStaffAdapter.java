package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointStaffAdapter implements StaffPort {

    private final CommonInternalFeignClient common;

    public JointStaffAdapter(CommonInternalFeignClient common) {
        this.common = common;
    }

    @Override
    public UserBrief getUser(String userId) {
        RemoteEnvelope<UserBrief> envelope = common.getUser(userId);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public List<DepartmentBrief> listDepartments(Boolean enabled, String keyword) {
        RemoteEnvelope<CommonInternalFeignClient.DepartmentItems> envelope = common.listDepartments(enabled, keyword);
        CommonInternalFeignClient.DepartmentItems data =
                JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
        return data.items() == null ? List.of() : List.copyOf(data.items());
    }

    @Override
    public DepartmentBrief getDepartment(String departmentId) {
        RemoteEnvelope<DepartmentBrief> envelope = common.getDepartment(departmentId);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public DoctorBrief getDoctor(String doctorId, String departmentId, String roleCode, Boolean outpatientOnly) {
        RemoteEnvelope<DoctorBrief> envelope = common.getDoctor(doctorId, departmentId, roleCode, outpatientOnly);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public PortPage<DoctorBrief> searchDoctors(DoctorSearchQuery query) {
        // DoctorSearchQuery 构造时已钳制 page>=1、size<=100；null 时给默认分页。
        DoctorSearchQuery safe = query == null
                ? new DoctorSearchQuery(null, null, null, null, null, 1, 20) : query;
        RemoteEnvelope<PortPage<DoctorBrief>> envelope = common.searchDoctors(safe);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public DoctorIdentity getDoctorByUser(String userId) {
        RemoteEnvelope<DoctorIdentity> envelope = common.getDoctorByUser(userId);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public NurseBrief getNurse(String nurseId) {
        RemoteEnvelope<NurseBrief> envelope = common.getNurse(nurseId);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public PortPage<NurseBrief> listNurses(NurseSearchQuery query) {
        NurseSearchQuery safe = query == null ? new NurseSearchQuery(null, null, null, 1, 20) : query;
        RemoteEnvelope<PortPage<NurseBrief>> envelope = common.listNurses(
                safe.departmentId(), safe.nurseType(), safe.status(), safe.page(), safe.size()
        );
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public NurseIdentity getNurseByUser(String userId) {
        RemoteEnvelope<NurseIdentity> envelope = common.getNurseByUser(userId);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }
}
