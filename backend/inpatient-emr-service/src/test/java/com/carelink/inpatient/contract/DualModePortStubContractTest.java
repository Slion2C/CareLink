package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.AuditPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.DiagnosticPort;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.OutpatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PharmacyPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGY T1A 10 个跨组 Port 本地 Stub 适配器契约红灯测试（严禁 Grok 删改断言）：
 * 验证 local-stub 模式下全部 10 个 Port 均正常注入且严格遵守 v1.3 医疗/财务安全红线。
 */
@SpringBootTest
@ActiveProfiles("test")
class DualModePortStubContractTest {

    @Autowired private PatientPort patientPort;
    @Autowired private StaffPort staffPort;
    @Autowired private OutpatientPort outpatientPort;
    @Autowired private BillingPort billingPort;
    @Autowired private AiPort aiPort;
    @Autowired private FilePort filePort;
    @Autowired private NotificationPort notificationPort;
    @Autowired private PharmacyPort pharmacyPort;
    @Autowired private DiagnosticPort diagnosticPort;
    @Autowired private AuditPort auditPort;
    @Autowired private ObjectMapper objectMapper;

    @Test
    @DisplayName("PatientPort：医保未知必须返回 null（禁默认 SELF_PAY），过敏 UNKNOWN 保留且不可伪造无过敏")
    void patientPortMustPreserveNullInsuranceAndUnknownAllergy() {
        var access = new PatientPort.PatientAccessContext(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_APPLICATION, null, null, null
        );
        PatientPort.PatientBasic unknownPatient = patientPort.getPatientBasic("P-UNKNOWN", access);
        assertThat(unknownPatient.insuranceType()).isNull();
        assertThat(unknownPatient.allergyStatus()).isEqualTo("UNKNOWN");

        PatientPort.AllergyProfile unknownAllergy = patientPort.getAllergies("P-UNKNOWN", access);
        assertThat(unknownAllergy.allergyStatus()).isEqualTo("UNKNOWN");

        assertThatThrownBy(() -> patientPort.getAllergies("P-FAIL", access))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
    }

    @Test
    @DisplayName("PatientPort COM-04 批量查人：任一项越权必须整批拒绝（403/50003）")
    void patientPortBatchMustRejectAllWhenAnyItemForbidden() {
        assertThatThrownBy(() -> patientPort.batchGetBasic(
                PatientPort.PatientAccessContext.PURPOSE_INPATIENT_RECORD,
                List.of(
                        new PatientPort.PatientBatchItem("P-10001", null, "E-10001", null),
                        new PatientPort.PatientBatchItem("P-FORBIDDEN", null, "E-99999", null)
                )
        )).isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    @DisplayName("StaffPort COM-15：住院护士筛选 INPATIENT 必须包含 BOTH 且排除 OUTPATIENT")
    void staffPortInpatientNurseFilterMustIncludeBothAndExcludeOutpatient() {
        StaffPort.PortPage<StaffPort.NurseBrief> page = staffPort.listNurses(
                new StaffPort.NurseSearchQuery("D01", "INPATIENT", "ACTIVE", 1, 20)
        );
        assertThat(page.items()).isNotEmpty();
        assertThat(page.items())
                .extracting(StaffPort.NurseBrief::nurseType)
                .contains("INPATIENT", "BOTH")
                .doesNotContain("OUTPATIENT");
    }

    @Test
    @DisplayName("OutpatientPort R026/R035：患者错配时 R026 返 valid=false，R035 拒绝访问")
    void outpatientPortMustValidatePatientMatch() {
        OutpatientPort.VisitValidity ok = outpatientPort.isVisitValid("REG-10001", "P-10001", LocalDate.of(2026, 12, 20));
        assertThat(ok.valid()).isTrue();

        OutpatientPort.VisitValidity mismatch = outpatientPort.isVisitValid("REG-10001", "P-OTHER", LocalDate.of(2026, 12, 20));
        assertThat(mismatch.valid()).isFalse();

        assertThatThrownBy(() -> outpatientPort.getRegistrationSummary("REG-10001", "P-OTHER"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    @DisplayName("BillingPort PAY-C01/02/03：同批次建单幂等返回同单，改金额返 50008")
    void billingPortMustBeIdempotentAndDetectConflicts() {
        var item = new BillingPort.PaymentItem("81001", "BED_FEE", "床位费",
                new BigDecimal("100.00"), new BigDecimal("2"), new BigDecimal("200.00"));
        var req1 = new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS-T1A-001", "U-10001", "P-10001",
                "住院结算费用", new BigDecimal("200.00"), List.of(item)
        );
        BillingPort.PayOrderView first = billingPort.createPayOrder(req1);
        BillingPort.PayOrderView replay = billingPort.createPayOrder(req1);

        assertThat(first.payOrderNo()).isNotBlank();
        assertThat(replay.payOrderNo()).isEqualTo(first.payOrderNo());
        assertThat(first.status()).isEqualTo("PENDING_PAYMENT");

        var itemChanged = new BillingPort.PaymentItem("81001", "BED_FEE", "床位费",
                new BigDecimal("150.00"), new BigDecimal("2"), new BigDecimal("300.00"));
        var reqConflict = new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS-T1A-001", "U-10001", "P-10001",
                "住院结算费用", new BigDecimal("300.00"), List.of(itemChanged)
        );
        assertThatThrownBy(() -> billingPort.createPayOrder(reqConflict))
                .isInstanceOf(DomainExceptions.IdempotencyConflictException.class);

        BillingPort.PayOrderStatusView status = billingPort.queryPayOrder(first.payOrderNo());
        assertThat(status.bizOrderNo()).isEqualTo("JS-T1A-001");
        assertThat(status.status()).isEqualTo("PENDING_PAYMENT");
    }

    @Test
    @DisplayName("FilePort COM-11/12/17：上传返回受控 fileId，bizId 错配禁止读取")
    void filePortMustEnforceBizBindingWithoutStorageUri() {
        byte[] payload = "{\"record\":\"demo\"}".getBytes(StandardCharsets.UTF_8);
        FilePort.FileMeta meta = filePort.uploadFile(new FilePort.FileUpload(
                "archive-01.json", "application/json", payload, FilePort.BIZ_EMR_ARCHIVE, "ARCH-1001"
        ));
        assertThat(meta.fileId()).isNotBlank();

        FilePort.FileDownload dl = filePort.downloadFile(meta.fileId(), FilePort.BIZ_EMR_ARCHIVE, "ARCH-1001");
        assertThat(dl.content()).isEqualTo(payload);

        assertThatThrownBy(() -> filePort.downloadFile(meta.fileId(), FilePort.BIZ_EMR_ARCHIVE, "ARCH-OTHER"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
    }

    @Test
    @DisplayName("AiPort、NotificationPort、PharmacyPort、DiagnosticPort、AuditPort 必须遵守 v1.3 边界")
    void aiNotificationPharmacyDiagnosticAuditMustFollowBoundaries() throws Exception {
        List<AiPort.AiStreamEvent> events = aiPort.chatStream(new AiPort.AiChatRequest(
                "req-sse-01", AiPort.InpatientAiScene.EMR_CHAT,
                List.of(new AiPort.AiMessage("user", "请总结病程要点")), "v1"
        )).collectList().block();
        assertThat(events).isNotEmpty();
        assertThat(events).extracting(AiPort.AiStreamEvent::event).contains("delta", "done");

        AiPort.AiStructuredResponse structured = aiPort.structured(new AiPort.AiStructuredRequest(
                "req-struct-01", AiPort.InpatientAiScene.EMR_GENERATION, "1",
                objectMapper.readTree("{\"recordType\":\"ADMISSION\"}")
        ));
        assertThat(structured.output()).isNotNull();

        NotificationPort.NotificationBatchResult notifyRes = notificationPort.sendBatch(
                List.of("U-1001", "U-1002", "U-1001"),
                NotificationPort.TEMPLATE_NURSING_TASK,
                Map.of("wardName", "心内科一病区"),
                "NURSING_TASK", "TASK-01"
        );
        assertThat(notifyRes.acceptedCount()).isEqualTo(2);

        PharmacyPort.DrugInfo drug = pharmacyPort.getDrug("DRUG-001");
        assertThat(drug.verified()).isFalse();
        assertThat(drug.sourceLabel()).isNotBlank();

        List<DiagnosticPort.LabResult> labs = diagnosticPort.getLabResults("E-10001");
        assertThat(labs).isNotEmpty();
        assertThat(labs).allSatisfy(l -> {
            assertThat(l.verified()).isFalse();
            assertThat(l.sourceLabel()).isNotBlank();
        });

        auditPort.log(new AuditPort.AuditEvent("U-1001", "TEST_AUDIT", "ENCOUNTER", "E-10001",
                "tr-audit-01", OffsetDateTime.now(ZoneOffset.UTC)));
    }
}
