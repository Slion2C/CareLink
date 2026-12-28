package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.outpatient.OutpatientCallService;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.PatientPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** N-01 签到双通道：患者本人自助签到放行、非本人/挂号不属本人拒绝、医生代签不变。 */
class PatientSelfCheckInTest {

    private OutpatientPort outpatient;
    private PatientPort patients;
    private StaffPort staff;
    private OutpatientCallService service;

    @BeforeEach
    void setUp() {
        outpatient = mock(OutpatientPort.class);
        patients = mock(PatientPort.class);
        staff = mock(StaffPort.class);
        IdempotencyGuard guard = mock(IdempotencyGuard.class);
        when(guard.execute(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());
        service = new OutpatientCallService(outpatient, staff, guard, Clock.systemUTC(),
                null, null, null, null, patients);
        when(outpatient.getRegistrationSummary("9001", "2001")).thenReturn(
                new OutpatientPort.RegistrationSummary("9001", "2001", "3001", "201",
                        LocalDate.now(), "08:00", "08:15", "RESERVED"));
        when(outpatient.checkIn(anyString(), anyString(), anyString())).thenReturn(
                new OutpatientPort.OutpatientCheckInView("9001", "2001", "3001", "201",
                        LocalDate.now(), 3, "CHECKED_IN", OffsetDateTime.now()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void loginAsPatient() {
        AuthenticatedActor actor = new AuthenticatedActor(
                "1002", "demo_patient", Set.of(RoleCode.PATIENT), Set.of(), null, "demo");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @Test
    void patientSelfCheckInSucceedsWithOwnRegistration() {
        loginAsPatient();
        when(patients.verifySelf("2001", "1002")).thenReturn(new PatientPort.SelfCheckResult(true));

        var view = service.checkIn("9001", "2001", "key-1");

        assertThat(view.status()).isEqualTo("CHECKED_IN");
        verify(outpatient).checkIn("9001", "3001", "key-1");
    }

    @Test
    void patientCheckInRejectedWhenNotSelf() {
        loginAsPatient();
        when(patients.verifySelf("2001", "1002")).thenReturn(new PatientPort.SelfCheckResult(false));

        assertThatThrownBy(() -> service.checkIn("9001", "2001", "key-2"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        verify(outpatient, never()).checkIn(anyString(), anyString(), anyString());
    }

    @Test
    void patientCheckInRejectedWhenRegistrationBelongsToAnother() {
        loginAsPatient();
        when(patients.verifySelf("2002", "1002")).thenReturn(new PatientPort.SelfCheckResult(true));
        when(outpatient.getRegistrationSummary("9001", "2002")).thenReturn(
                new OutpatientPort.RegistrationSummary("9001", "2001", "3001", "201",
                        LocalDate.now(), "08:00", "08:15", "RESERVED"));

        assertThatThrownBy(() -> service.checkIn("9001", "2002", "key-3"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        verify(outpatient, never()).checkIn(anyString(), anyString(), anyString());
    }

    @Test
    void patientCheckInRequiresPatientId() {
        loginAsPatient();

        assertThatThrownBy(() -> service.checkIn("9001", null, "key-4"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    private void loginAsDoctor() {
        AuthenticatedActor actor = new AuthenticatedActor(
                "1003", "demo_doctor", Set.of(RoleCode.DOCTOR), Set.of(), null, "demo");
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
        when(staff.getDoctorByUser("1003")).thenReturn(
                new StaffPort.DoctorIdentity("3001", "ACTIVE"));
    }

    @Test
    void doctorCheckInWithPatientHintSucceedsWhenSummaryMatches() {
        loginAsDoctor();
        when(outpatient.getRegistrationSummary("9001", "2001", "3001")).thenReturn(
                new OutpatientPort.RegistrationSummary("9001", "2001", "3001", "201",
                        LocalDate.now().plusDays(1), "08:00", "08:15", "RESERVED"));

        var view = service.checkIn("9001", "2001", "key-5");

        assertThat(view.status()).isEqualTo("CHECKED_IN");
        verify(outpatient).checkIn("9001", "3001", "key-5");
    }

    @Test
    void doctorCheckInWithMismatchedPatientHintRejected() {
        loginAsDoctor();
        when(outpatient.getRegistrationSummary("9001", "2002", "3001")).thenReturn(
                new OutpatientPort.RegistrationSummary("9001", "2001", "3001", "201",
                        LocalDate.now().plusDays(1), "08:00", "08:15", "RESERVED"));

        assertThatThrownBy(() -> service.checkIn("9001", "2002", "key-6"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        verify(outpatient, never()).checkIn(anyString(), anyString(), anyString());
    }

    @Test
    void doctorCheckInWithHintRejectedWhenRegistrationBelongsToAnotherDoctor() {
        loginAsDoctor();
        when(outpatient.getRegistrationSummary("9001", "2001", "3001")).thenReturn(
                new OutpatientPort.RegistrationSummary("9001", "2001", "3002", "201",
                        LocalDate.now().plusDays(1), "08:00", "08:15", "RESERVED"));

        assertThatThrownBy(() -> service.checkIn("9001", "2001", "key-7"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        verify(outpatient, never()).checkIn(anyString(), anyString(), anyString());
    }
}
