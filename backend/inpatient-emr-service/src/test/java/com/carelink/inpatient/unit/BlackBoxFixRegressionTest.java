package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BlackBoxFixRegressionTest {

    @Test
    void attendingDemoAccountMapsToAttendingDoctorNotResidentAuthor() {
        StubStaffPort staff = new StubStaffPort();
        assertThat(staff.getDoctorByUser("90002").doctorId()).isEqualTo("3001");
        assertThat(staff.getDoctorByUser("90003").doctorId()).isEqualTo("3003");
        assertThat(staff.getDoctorByUser("90004").doctorId()).isEqualTo("3004");
    }
}
