package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.allergy.AllergyService;
import com.carelink.inpatient.application.emr.EmrReviewSignService;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyEventMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyProfileMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientAllergyMapper;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * joint 模式下本地病历/病区科室（1001）与余组医生科室（201）未对齐时：
 * 医生档案核对不得误报缺失，作者/责任医生可签审，责任医生可读过敏史。
 */
class JointDoctorProfileAndAllergyAccessTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static StaffPort.DoctorBrief doctorBrief() {
        return new StaffPort.DoctorBrief("3001", "林知夏", "主治医师", "ACTIVE",
                List.of(new StaffPort.DoctorDepartment("201", "普通内科", true, true)));
    }

    @Test
    @DisplayName("医生档案核对不带科室过滤，不把科室不匹配误报为没有档案")
    void requireActiveDoctorByUserDoesNotFilterByDepartment() {
        StaffPort staffPort = mock(StaffPort.class, CALLS_REAL_METHODS);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        when(staffPort.getDoctor("3001", null)).thenReturn(doctorBrief());

        StaffPort.DoctorBrief doctor = staffPort.requireActiveDoctorByUser("1003");

        assertThat(doctor.doctorId()).isEqualTo("3001");
        verify(staffPort, never()).getDoctor(eq("3001"), anyString());
    }

    @Test
    @DisplayName("签审科室门禁：作者本人跨科室放行，非本科室无责任关系拒绝")
    void signDepartmentGateAllowsAuthorAndRejectsStranger() {
        EmrReviewSignService service = mock(EmrReviewSignService.class, CALLS_REAL_METHODS);
        EmrRecordEntity record = new EmrRecordEntity();
        record.setDepartmentId(1001L);
        record.setAuthorDoctorId(3001L);

        assertThatCode(() -> service.assertSignDepartment(record, doctorBrief(), 3001L))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> service.assertSignDepartment(record, doctorBrief(), 3002L))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("非本科室医生不能签审该病历");
    }

    @Test
    @DisplayName("住院过敏：责任主治跨科室可读，余组 verify 未同步患者时回落本地责任判定")
    void inpatientAllergyAllowsResponsibleDoctorWhenYuVerifyDenies() {
        InpatientEncounterRepository encounterRepository = mock(InpatientEncounterRepository.class);
        PatientPort patientPort = mock(PatientPort.class);
        StaffPort staffPort = mock(StaffPort.class);
        InpatientEncounterEntity encounter = new InpatientEncounterEntity();
        encounter.setId(9001L);
        encounter.setPatientId(10004L);
        encounter.setAdmittingDepartmentId(1001L);
        encounter.setAttendingDoctorId(3001L);
        when(encounterRepository.selectById(9001L)).thenReturn(encounter);
        when(staffPort.getDoctorByUser("1003"))
                .thenReturn(new StaffPort.DoctorIdentity("3001", "ACTIVE"));
        when(patientPort.verifyAccess(eq("10004"), any()))
                .thenReturn(new PatientPort.AccessCheckResult(false, "10004", null));

        AllergyService service = new AllergyService(
                mock(AllergyProfileMapper.class), mock(PatientAllergyMapper.class),
                mock(AllergyEventMapper.class), encounterRepository,
                mock(InpatientApplicationMapper.class), mock(WardRepository.class),
                patientPort, staffPort, mock(IdempotencyGuard.class), new ObjectMapper(),
                Clock.systemUTC(), mock(PlatformTransactionManager.class));
        AuthenticatedActor actor = new AuthenticatedActor("1003", "林知夏",
                Set.of(RoleCode.DOCTOR, RoleCode.ATTENDING), Set.of(), "201", "YU_JWT",
                Set.of(), WorkstationMode.INPATIENT);
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));

        var profile = service.getProfile("10004", "INPATIENT_RECORD", "9001", null, null);

        assertThat(profile.patientId()).isEqualTo("10004");
        assertThat(profile.allergyStatus()).isEqualTo("UNKNOWN");
    }
}
