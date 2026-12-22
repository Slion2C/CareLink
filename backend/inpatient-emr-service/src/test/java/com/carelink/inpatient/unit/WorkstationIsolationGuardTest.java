package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.WorkstationGuard;
import com.carelink.inpatient.infrastructure.security.WorkstationMode;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkstationIsolationGuardTest {

    private static AuthenticatedActor actor(RoleCode role, WorkstationMode workstation) {
        return new AuthenticatedActor(
                "90003", "demo_attending", Set.of(role), Set.of("W01"), "1001", "JWT", Set.of(), workstation);
    }

    @Test
    void workstationModeParsesOptionalAndRejectsUnknownValues() {
        assertThat(WorkstationMode.parseOptional(null)).isNull();
        assertThat(WorkstationMode.parseOptional("  ")).isNull();
        assertThat(WorkstationMode.parseOptional("INPATIENT")).isEqualTo(WorkstationMode.INPATIENT);
        assertThat(WorkstationMode.parseOptional(" outpatient ")).isEqualTo(WorkstationMode.OUTPATIENT);
        assertThatThrownBy(() -> WorkstationMode.parseOptional("BAD_PORTAL"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void outpatientWorkstationLosesWardAccessAndIsBlockedOnInpatientResources() {
        AuthenticatedActor outpatient = actor(RoleCode.ATTENDING, WorkstationMode.OUTPATIENT);
        assertThat(outpatient.isOutpatientWorkstation()).isTrue();
        assertThat(outpatient.isInpatientWorkstation()).isFalse();
        assertThat(outpatient.canAccessWard("W01")).isFalse();

        AuthenticatedActor legacy = new AuthenticatedActor(
                "90003", "demo_attending", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT");
        assertThat(legacy.workstation()).isNull();
        assertThat(legacy.canAccessWard("W01")).isTrue();

        WorkstationGuard.assertEmrCategoryAllowed(outpatient, "OUTPATIENT");
        assertForbidden(() -> WorkstationGuard.assertEmrCategoryAllowed(outpatient, "INPATIENT"));

        WorkstationGuard.assertAllergyPurposeAllowed(outpatient, "OUTPATIENT");
        assertForbidden(() -> WorkstationGuard.assertAllergyPurposeAllowed(outpatient, "INPATIENT"));
        assertForbidden(() -> WorkstationGuard.assertAllergyPurposeAllowed(outpatient, "INPATIENT_RECORD"));

        WorkstationGuard.assertOutpatientArchiveToolAllowed(outpatient, null, "OUTPATIENT");
        assertForbidden(() -> WorkstationGuard.assertOutpatientArchiveToolAllowed(outpatient, "1", "OUTPATIENT"));
        assertForbidden(() -> WorkstationGuard.assertOutpatientArchiveToolAllowed(outpatient, null, "INPATIENT"));
    }

    @Test
    void inpatientWorkstationRejectsOutpatientResourcesAndLegacyActorIsNoOp() {
        AuthenticatedActor inpatient = actor(RoleCode.ATTENDING, WorkstationMode.INPATIENT);
        assertThat(inpatient.canAccessWard("W01")).isTrue();

        WorkstationGuard.assertEmrCategoryAllowed(inpatient, "INPATIENT");
        assertForbidden(() -> WorkstationGuard.assertEmrCategoryAllowed(inpatient, "OUTPATIENT"));

        WorkstationGuard.assertAllergyPurposeAllowed(inpatient, "INPATIENT");
        WorkstationGuard.assertAllergyPurposeAllowed(inpatient, "INPATIENT_APPLICATION");
        WorkstationGuard.assertAllergyPurposeAllowed(inpatient, "INPATIENT_RECORD");
        WorkstationGuard.assertAllergyPurposeAllowed(inpatient, "NURSING");
        assertForbidden(() -> WorkstationGuard.assertAllergyPurposeAllowed(inpatient, "OUTPATIENT"));

        WorkstationGuard.assertOutpatientArchiveToolAllowed(inpatient, "1", "INPATIENT");
        assertForbidden(() -> WorkstationGuard.assertOutpatientArchiveToolAllowed(inpatient, null, "OUTPATIENT"));

        AuthenticatedActor legacy = new AuthenticatedActor(
                "90003", "demo_attending", Set.of(RoleCode.ATTENDING), Set.of("W01"), "1001", "JWT");
        WorkstationGuard.assertEmrCategoryAllowed(legacy, "OUTPATIENT");
        WorkstationGuard.assertAllergyPurposeAllowed(legacy, "OUTPATIENT");
        WorkstationGuard.assertOutpatientArchiveToolAllowed(legacy, "1", "INPATIENT");
    }

    @Test
    void stubStaffPortMapsDemoIdentities90001To90007() {
        StubStaffPort port = new StubStaffPort();
        assertThat(port.getUser("90001").realName()).isEqualTo("演示管理员");
        assertThat(port.getUser("90002").realName()).isEqualTo("演示住院医师");
        assertThat(port.getUser("90003").realName()).isEqualTo("演示主治医师");
        assertThat(port.getUser("90004").realName()).isEqualTo("演示主任医师");
        assertThat(port.getUser("90005").realName()).isEqualTo("演示护士");
        assertThat(port.getUser("90006").realName()).isEqualTo("演示护士长");
        assertThat(port.getUser("90007").realName()).isEqualTo("演示质控员");

        assertThat(port.getDoctorByUser("90002").doctorId()).isEqualTo("3001");
        assertThat(port.getDoctorByUser("90003").doctorId()).isEqualTo("3001");
        assertThat(port.getDoctorByUser("90004").doctorId()).isEqualTo("3004");

        StaffPort.NurseIdentity nurse = port.getNurseByUser("90005");
        assertThat(nurse.nurseId()).isEqualTo("4011");
        assertThat(nurse.nurseType()).isEqualTo("INPATIENT");
        StaffPort.NurseIdentity headNurse = port.getNurseByUser("90006");
        assertThat(headNurse.nurseId()).isEqualTo("4010");
        assertThat(headNurse.nurseType()).isEqualTo("INPATIENT");

        assertThatThrownBy(() -> port.getDoctorByUser("90001"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThatThrownBy(() -> port.getDoctorByUser("90005"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThatThrownBy(() -> port.getDoctorByUser("90007"))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
    }

    private static void assertForbidden(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .extracting(ex -> ((DomainExceptions.AccessDeniedForResourceException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
    }
}
