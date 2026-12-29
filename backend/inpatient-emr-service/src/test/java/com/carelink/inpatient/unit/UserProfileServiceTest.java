package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.auth.UserProfileService;
import com.carelink.inpatient.application.auth.UserProfileService.UserProfileView;
import com.carelink.inpatient.application.config.ConfigModels.WardView;
import com.carelink.inpatient.application.config.WardConfigService;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UserProfileServiceTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void aggregatesHeadNurseProfileWithEmployeeNoTitleDepartmentAndScopedWards() {
        StaffPort staffPort = mock(StaffPort.class);
        WardConfigService wardConfigService = mock(WardConfigService.class);
        setActor(new AuthenticatedActor(
                "2137887609777201154",
                "演示护士长",
                Set.of(RoleCode.HEAD_NURSE, RoleCode.NURSE),
                Set.of("2136419946375458818"),
                "211",
                "YU_JWT",
                Set.of(),
                WorkstationMode.INPATIENT
        ));
        when(staffPort.getUser("2137887609777201154"))
                .thenReturn(new StaffPort.UserBrief("2137887609777201154", "演示护士长", "ENABLED"));
        when(staffPort.getNurseByUser("2137887609777201154"))
                .thenReturn(new StaffPort.NurseIdentity("2137887609982722050", "211", "INPATIENT", "ACTIVE"));
        when(staffPort.getNurse("2137887609982722050"))
                .thenReturn(new StaffPort.NurseBrief(
                        "2137887609982722050", "2137887609777201154", "DEMO-HN001",
                        "演示护士长", "211", "心血管内科", "INPATIENT", "护士长", "ACTIVE"));
        when(staffPort.getDepartment("211"))
                .thenReturn(new StaffPort.DepartmentBrief("211", "DEMO_CARDIO", "心血管内科", null, "ENABLED"));
        when(wardConfigService.listWards(null, "ACTIVE"))
                .thenReturn(List.of(
                        ward("2136419946375458818", "W01", "心血管内科病区", "211"),
                        ward("2136419946375458819", "W02", "呼吸内科病区", "207")
                ));

        UserProfileView view = new UserProfileService(staffPort, wardConfigService).currentProfile();

        assertThat(view.displayName()).isEqualTo("演示护士长");
        assertThat(view.accountStatus()).isEqualTo("ENABLED");
        assertThat(view.staffType()).isEqualTo("NURSE");
        assertThat(view.staffId()).isEqualTo("2137887609982722050");
        assertThat(view.employeeNo()).isEqualTo("DEMO-HN001");
        assertThat(view.title()).isEqualTo("护士长");
        assertThat(view.nurseType()).isEqualTo("INPATIENT");
        assertThat(view.departmentName()).isEqualTo("心血管内科");
        assertThat(view.departmentCode()).isEqualTo("DEMO_CARDIO");
        assertThat(view.wardScopeType()).isEqualTo("SCOPED");
        assertThat(view.wards()).extracting(UserProfileService.WardItem::wardCode)
                .containsExactly("W01");
    }

    @Test
    void aggregatesDoctorProfileWithSpecialtyDepartmentsAndOutpatientFlag() {
        StaffPort staffPort = mock(StaffPort.class);
        WardConfigService wardConfigService = mock(WardConfigService.class);
        setActor(new AuthenticatedActor(
                "332200",
                "周亦宁",
                Set.of(RoleCode.DOCTOR, RoleCode.ATTENDING),
                Set.of(),
                "211",
                "YU_JWT",
                Set.of(),
                WorkstationMode.OUTPATIENT
        ));
        when(staffPort.getUser("332200"))
                .thenReturn(new StaffPort.UserBrief("332200", "周亦宁", "ENABLED"));
        when(staffPort.getDoctorByUser("332200"))
                .thenReturn(new StaffPort.DoctorIdentity("332200", "3322", "周亦宁", "211", "心血管内科"));
        when(staffPort.getDoctor("3322", null))
                .thenReturn(new StaffPort.DoctorBrief(
                        "3322", "周亦宁", "主治医师", "心悸、血压异常",
                        List.of("心悸", "血压异常"), "ACTIVE",
                        List.of(new StaffPort.DoctorDepartment("211", "心血管内科", true, true)),
                        "332200", "DOC-3322"));
        when(staffPort.getDepartment("211"))
                .thenReturn(new StaffPort.DepartmentBrief("211", "DEMO_CARDIO", "心血管内科", null, "ENABLED"));
        when(wardConfigService.listWards(null, "ACTIVE"))
                .thenReturn(List.of(ward("2136419946375458818", "W01", "心血管内科病区", "211")));

        UserProfileView view = new UserProfileService(staffPort, wardConfigService).currentProfile();

        assertThat(view.staffType()).isEqualTo("DOCTOR");
        assertThat(view.title()).isEqualTo("主治医师");
        assertThat(view.employeeNo()).isEqualTo("DOC-3322");
        assertThat(view.specialty()).isEqualTo("心悸、血压异常");
        assertThat(view.specialtyTags()).containsExactly("心悸", "血压异常");
        assertThat(view.outpatientEnabled()).isTrue();
        assertThat(view.departments()).hasSize(1);
        assertThat(view.wardScopeType()).isEqualTo("DEPARTMENT");
        assertThat(view.wards()).extracting(UserProfileService.WardItem::wardName)
                .containsExactly("心血管内科病区");
    }

    @Test
    void degradesGracefullyWhenRemoteStaffLookupsFail() {
        StaffPort staffPort = mock(StaffPort.class);
        WardConfigService wardConfigService = mock(WardConfigService.class);
        setActor(new AuthenticatedActor(
                "1001",
                "演示管理员",
                Set.of(RoleCode.ADMIN),
                Set.of(),
                null,
                "YU_JWT",
                Set.of(),
                WorkstationMode.INPATIENT
        ));
        when(staffPort.getUser("1001")).thenThrow(new DomainExceptions.ResourceNotFoundException("not found"));
        when(wardConfigService.listWards(null, "ACTIVE"))
                .thenReturn(List.of(
                        ward("1", "W01", "心血管内科病区", "211"),
                        ward("2", "W02", "呼吸内科病区", "207")
                ));

        UserProfileView view = new UserProfileService(staffPort, wardConfigService).currentProfile();

        assertThat(view.displayName()).isEqualTo("演示管理员");
        assertThat(view.staffType()).isEqualTo("ADMIN");
        assertThat(view.accountStatus()).isNull();
        assertThat(view.wardScopeType()).isEqualTo("ALL");
        assertThat(view.wards()).hasSize(2);
    }

    private static void setActor(AuthenticatedActor actor) {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    private static WardView ward(String id, String code, String name, String deptId) {
        return new WardView(id, code, name, deptId, "住院部3层", "MIXED", false, "ACTIVE", null);
    }
}
