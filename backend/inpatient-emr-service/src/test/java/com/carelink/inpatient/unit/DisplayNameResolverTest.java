package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubPatientPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 编号展示修复：姓名解析成功给姓名、失败降级 null，绝不把编号当姓名、绝不阻断列表。 */
class DisplayNameResolverTest {

    private final DisplayNameResolver resolver =
            new DisplayNameResolver(new StubStaffPort(), new StubPatientPort());

    @Test
    void resolvesDoctorNurseAndDepartmentNames() {
        Map<String, String> doctors = resolver.doctorNames(List.of("3001", "3003"));
        assertNotNull(doctors.get("3001"));
        assertTrue(!doctors.get("3001").isBlank());
        assertEquals("吴秀英", resolver.nurseName("4010"));
        assertEquals("心内科", resolver.departmentName("1001"));
    }

    @Test
    void unknownIdsDegradeToNullInsteadOfIdAsName() {
        assertNull(resolver.doctorName("999999"));
        assertNull(resolver.nurseName("999999"));
        assertNull(resolver.departmentName("999999"));
        assertNull(resolver.patientName("999999", new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD, null, "1", null)));
    }

    @Test
    void patientNamesBatchAndPartialFailureFallback() {
        Map<String, String> names = resolver.patientNames(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                List.of(
                        new PatientPort.PatientBatchItem("10001", null, "1", null),
                        new PatientPort.PatientBatchItem("10005", null, "2", null)));
        assertEquals("张心内", names.get("10001"));
        assertEquals("周过敏", names.get("10005"));

        // 整批含越权患者时逐个重试：可解析者照常返回，越权者为 null。
        Map<String, String> partial = resolver.patientNames(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION,
                List.of(
                        new PatientPort.PatientBatchItem("10001", null, null, "11"),
                        new PatientPort.PatientBatchItem("10003", null, null, "12")));
        assertEquals("张心内", partial.get("10001"));
        assertNull(partial.get("10003"));
    }
}
