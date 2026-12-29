package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.emr.ClinicalAccess;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 全站病区校验统一回落：联调登录科室 201、wardIds 未下发，
 * 本地病区/科室 1001 未命中时，责任主治/住院医师/责任护士放行，
 * 非责任人（即便同科室）仍拒绝，不放大到同科室写操作。
 */
class WardResponsibleFallbackTest {

    private final StaffPort staffPort = mock(StaffPort.class);

    @Test
    void attendingAndResidentAndPrimaryNursePassWithoutWardHit() {
        InpatientEncounterEntity encounter = encounter(5001L, 3001L, 3002L, 4001L);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        when(staffPort.getDoctorByUser("1004"))
                .thenReturn(new StaffPort.DoctorIdentity("3002", "ACTIVE"));
        when(staffPort.getNurseByUser("1007"))
                .thenReturn(new StaffPort.NurseIdentity("4001", "201", "NURSE", "ACTIVE"));

        // 林知夏口径：科室 201、wardIds 空，病区 W01/科室 1001 均未命中
        assertThatCode(() -> ClinicalAccess.assertWardOrResponsible(
                actor("1003", RoleCode.ATTENDING, Set.of(), "201"),
                encounter, "W01", staffPort, "无权访问该病区的出院流程"))
                .doesNotThrowAnyException();
        assertThatCode(() -> ClinicalAccess.assertWardOrResponsible(
                actor("1004", RoleCode.RESIDENT, Set.of(), "201"),
                encounter, "W01", staffPort, "无权访问该病区"))
                .doesNotThrowAnyException();
        assertThatCode(() -> ClinicalAccess.assertWardOrResponsible(
                actor("1007", RoleCode.NURSE, Set.of(), "201"),
                encounter, "W01", staffPort, "无权访问该病区"))
                .doesNotThrowAnyException();
    }

    @Test
    void nonResponsibleSameDepartmentStillDenied() {
        InpatientEncounterEntity encounter = encounter(5001L, 3001L, 3002L, 4001L);
        when(staffPort.getDoctorByUser("1005"))
                .thenReturn(new StaffPort.DoctorIdentity("3009", "ACTIVE"));

        assertThatThrownBy(() -> ClinicalAccess.assertWardOrResponsible(
                actor("1005", RoleCode.ATTENDING, Set.of(), "1001"),
                encounter, "W01", staffPort, "无权访问该病区的出院流程"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("无权访问该病区的出院流程");
    }

    @Test
    void wardHitAndAdminPassWithoutStaffLookup() {
        InpatientEncounterEntity encounter = encounter(5001L, 3001L, null, null);
        assertThatCode(() -> ClinicalAccess.assertWardOrResponsible(
                actor("1005", RoleCode.ATTENDING, Set.of("W01"), "201"),
                encounter, "W01", staffPort, "无权"))
                .doesNotThrowAnyException();
        assertThatCode(() -> ClinicalAccess.assertWardOrResponsible(
                actor("1", RoleCode.ADMIN, Set.of(), "201"),
                encounter, "W01", staffPort, "无权"))
                .doesNotThrowAnyException();
    }

    @Test
    void responsibleEncounterIdsFiltersWardList() {
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        List<InpatientEncounterEntity> encounters = List.of(
                encounter(5001L, 3001L, null, null),
                encounter(5002L, 3009L, null, null),
                encounter(5003L, null, 3001L, null));

        assertThat(ClinicalAccess.responsibleEncounterIds(
                actor("1003", RoleCode.ATTENDING, Set.of(), "201"), encounters, staffPort))
                .containsExactlyInAnyOrder(5001L, 5003L);
    }

    private static AuthenticatedActor actor(String userId, RoleCode role, Set<String> wardIds, String dept) {
        return new AuthenticatedActor(userId, "user_" + userId, Set.of(role), wardIds, dept, "JWT");
    }

    private static InpatientEncounterEntity encounter(
            long id, Long attending, Long resident, Long nurse) {
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(id);
        encounter.setWardId(901L);
        encounter.setAdmittingDepartmentId(1001L);
        encounter.setAttendingDoctorId(attending);
        encounter.setResidentDoctorId(resident);
        encounter.setPrimaryNurseId(nurse);
        return encounter;
    }
}
