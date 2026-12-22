package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.FilePort;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubFilePort;
import com.carelink.inpatient.infrastructure.integration.stub.StubNotificationPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubStaffPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StubBoundaryTest {

    @Test
    void fileStaffAndNotificationRejectBlankInputsAndNursesArePaged() {
        StubFilePort files = new StubFilePort();
        assertThatThrownBy(() -> files.uploadFile(new FilePort.FileUpload(
                "", "application/json", new byte[]{1}, FilePort.BIZ_EMR_ARCHIVE, "ARCH-1")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> files.uploadFile(new FilePort.FileUpload(
                "a.json", "", new byte[]{1}, FilePort.BIZ_EMR_ARCHIVE, "ARCH-1")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> files.downloadFile(null, FilePort.BIZ_EMR_ARCHIVE, "ARCH-1"))
                .isInstanceOf(DomainExceptions.ValidationException.class);

        StubStaffPort staff = new StubStaffPort();
        assertThatThrownBy(() -> staff.getUser(null))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        StaffPort.PortPage<StaffPort.NurseBrief> page = staff.listNurses(
                new StaffPort.NurseSearchQuery("D01", "INPATIENT", "ACTIVE", 1, 1)
        );
        assertThat(page.items()).hasSize(1);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items().get(0).nurseType()).isIn("INPATIENT", "BOTH");

        StubNotificationPort notifications = new StubNotificationPort();
        assertThatThrownBy(() -> notifications.sendBatch(
                List.of(), NotificationPort.TEMPLATE_NURSING_TASK, Map.of(), "NURSING_TASK", "TASK-1"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> notifications.sendBatch(
                null, NotificationPort.TEMPLATE_NURSING_TASK, Map.of(), "NURSING_TASK", "TASK-1"))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> notifications.sendBatch(
                List.of("U-1"), NotificationPort.TEMPLATE_NURSING_TASK, Map.of(), "NURSING_TASK", "TASK-1", ""))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    void paymentRequestRejectsForeignBizTypeNullLineBadScaleAndUnknownItemType() {
        BillingPort.PaymentItem valid = new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费", new BigDecimal("100.00"), new BigDecimal("2"), new BigDecimal("200.00")
        );
        assertThatThrownBy(() -> new BillingPort.PaymentCreateRequest(
                "OUTPATIENT", "JS-1", "U1", "P1", "门诊", new BigDecimal("200.00"), List.of(valid)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS-1", "U1", "P1", "住院结算",
                new BigDecimal("200.00"), Arrays.asList(valid, null)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费", new BigDecimal("100.000"), new BigDecimal("2"), new BigDecimal("200.00")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费", new BigDecimal("100.00"), new BigDecimal("1.0000"), new BigDecimal("100.00")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> new BillingPort.PaymentItem(
                "81001", "UNKNOWN_FEE", "未知费用", new BigDecimal("100.00"), new BigDecimal("1"), new BigDecimal("100.00")))
                .isInstanceOf(DomainExceptions.ValidationException.class);
    }
}
