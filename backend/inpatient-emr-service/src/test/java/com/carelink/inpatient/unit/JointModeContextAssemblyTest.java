package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.joint.JointAiAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointBillingAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointFileAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiDrugAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiExamAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointNotificationAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointOutpatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointPatientAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointStaffAdapter;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.AuditPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.DiagnosticPort;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PharmacyPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubAuditPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubDiagnosticPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPharmacyPort;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * joint 模式装配：跨组 HTTP 适配器替换 local-stub，药品/检验/审计桩仍保留。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "carelink.integration.mode=joint")
class JointModeContextAssemblyTest {

    @Autowired
    private PatientPort patientPort;
    @Autowired
    private StaffPort staffPort;
    @Autowired
    private OutpatientPort outpatientPort;
    @Autowired
    private BillingPort billingPort;
    @Autowired
    private AiPort aiPort;
    @Autowired
    private FilePort filePort;
    @Autowired
    private NotificationPort notificationPort;
    @Autowired
    private PharmacyPort pharmacyPort;
    @Autowired
    private DiagnosticPort diagnosticPort;
    @Autowired
    private AuditPort auditPort;
    @Autowired
    private LiExamPort liExamPort;
    @Autowired
    private LiDrugPort liDrugPort;

    @Test
    void jointModeLoadsHttpAdaptersAndKeepsLocalClinicalStubs() {
        assertThat(patientPort).isInstanceOf(JointPatientAdapter.class);
        assertThat(staffPort).isInstanceOf(JointStaffAdapter.class);
        assertThat(outpatientPort).isInstanceOf(JointOutpatientAdapter.class);
        assertThat(billingPort).isInstanceOf(JointBillingAdapter.class);
        assertThat(aiPort).isInstanceOf(JointAiAdapter.class);
        assertThat(filePort).isInstanceOf(JointFileAdapter.class);
        assertThat(notificationPort).isInstanceOf(JointNotificationAdapter.class);
        assertThat(liExamPort).isInstanceOf(JointLiExamAdapter.class);
        assertThat(liDrugPort).isInstanceOf(JointLiDrugAdapter.class);
        assertThat(pharmacyPort).isInstanceOf(StubPharmacyPort.class);
        assertThat(diagnosticPort).isInstanceOf(StubDiagnosticPort.class);
        assertThat(auditPort).isInstanceOf(StubAuditPort.class);
    }
}
