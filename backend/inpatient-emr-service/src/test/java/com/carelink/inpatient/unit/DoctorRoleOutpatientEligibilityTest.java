package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DoctorRoleOutpatientEligibilityTest {

    private final StubStaffPort staff = new StubStaffPort();

    @Test
    void newRolesAreStaffButNotClinicalOrSigningRoles() {
        assertThat(RoleCode.values()).hasSize(11);
        assertThat(RoleCode.DOCTOR.isClinicalDoctor()).isTrue();
        assertThat(RoleCode.EXAM_DOCTOR.isStaff()).isTrue();
        assertThat(RoleCode.PHARMACIST.isStaff()).isTrue();
        assertThat(RoleCode.EXAM_DOCTOR.isOutpatientClinicalRole()).isFalse();
        assertThat(RoleCode.PHARMACIST.isOutpatientClinicalRole()).isFalse();
        assertThat(RoleCode.DOCTOR.canSignEmr()).isFalse();
        assertThat(RoleCode.EXAM_DOCTOR.canSignEmr()).isFalse();
        assertThat(RoleCode.PHARMACIST.canSignEmr()).isFalse();
    }

    @Test
    void dualRoleDoctorOnlyHasOutpatientEligibilityInEnabledDepartment() {
        StaffPort.DoctorBrief doctor = staff.requireOutpatientDoctor("3001", "1001");
        assertThat(doctor.departments()).extracting(StaffPort.DoctorDepartment::departmentId)
                .containsExactly("1001");
        assertThat(doctor.departments().get(0).outpatientEnabled()).isTrue();

        assertThatThrownBy(() -> staff.requireOutpatientDoctor("3001", "1002"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> staff.requireOutpatientDoctor("3001", "1003"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);

        // 同一 doctorId 仍可按检查岗位查询，住院/科室关联查询不要求门诊开关。
        assertThat(staff.getDoctor("3001", "1003", "EXAM_DOCTOR", null).doctorId()).isEqualTo("3001");
        assertThat(staff.getDoctor("3001", "1002").doctorId()).isEqualTo("3001");
    }

    @Test
    void pureExamDoctorAndPharmacistHaveNoOutpatientEligibility() {
        assertThat(staff.getDoctorByUser("2005").doctorId()).isEqualTo("3005");
        assertThat(staff.getDoctorByUser("2006").doctorId()).isEqualTo("3006");
        assertThatThrownBy(() -> staff.requireOutpatientDoctor("3005", "1003"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThatThrownBy(() -> staff.requireAnyOutpatientDoctor("3006"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    void searchFiltersByRoleAndOutpatientEligibility() {
        StaffPort.PortPage<StaffPort.DoctorBrief> examDoctors = staff.searchDoctors(
                new StaffPort.DoctorSearchQuery(null, List.of("1003"), true, "EXAM_DOCTOR", null, 1, 20));
        assertThat(examDoctors.items()).extracting(StaffPort.DoctorBrief::doctorId)
                .containsExactlyInAnyOrder("3001", "3005");

        StaffPort.PortPage<StaffPort.DoctorBrief> outpatient = staff.searchDoctors(
                new StaffPort.DoctorSearchQuery(null, List.of("1002"), true, null, true, 1, 20));
        assertThat(outpatient.items()).extracting(StaffPort.DoctorBrief::doctorId)
                .containsExactly("3002");

        StaffPort.PortPage<StaffPort.DoctorBrief> inpatientCandidates = staff.searchDoctors(
                new StaffPort.DoctorSearchQuery(null, List.of("1002"), true, "DOCTOR", null, 1, 20));
        assertThat(inpatientCandidates.items()).extracting(StaffPort.DoctorBrief::doctorId)
                .containsExactlyInAnyOrder("3001", "3002");
    }
}
