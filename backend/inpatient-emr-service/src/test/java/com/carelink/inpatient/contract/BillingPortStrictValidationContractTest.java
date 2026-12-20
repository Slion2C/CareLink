package com.carelink.inpatient.contract;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AGY PAY-C01/03 严格金额与明细契约红灯测试（严禁 Grok 删改断言）：
 * 对齐联合设计 02_服务间接口第 3 节：items 至少一行、数量 > 0 且最多三位小数、行金额勾稽一致、退款 reasonCode 必须为 INPATIENT_CANCEL。
 */
class BillingPortStrictValidationContractTest {

    @Test
    @DisplayName("PAY-C01 明细为空、数量<=0、数量超 3 位小数或金额合计不符必须拒绝")
    void paymentCreateRequestMustValidateItemsAndAmounts() {
        assertThatThrownBy(() -> new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS01", "U1", "P1",
                "住院结算", new BigDecimal("100.00"), List.of()
        )).isInstanceOf(DomainExceptions.ValidationException.class);

        assertThatThrownBy(() -> new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费",
                new BigDecimal("100.00"), new BigDecimal("0"), new BigDecimal("0.00")
        )).isInstanceOf(DomainExceptions.ValidationException.class);

        assertThatThrownBy(() -> new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费",
                new BigDecimal("100.00"), new BigDecimal("1.2345"), new BigDecimal("123.45")
        )).isInstanceOf(DomainExceptions.ValidationException.class);

        var mismatchedLine = new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费",
                new BigDecimal("100.00"), new BigDecimal("2"), new BigDecimal("200.00")
        );
        assertThatThrownBy(() -> new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS02", "U1", "P1",
                "住院结算", new BigDecimal("250.00"), List.of(mismatchedLine)
        )).isInstanceOf(DomainExceptions.ValidationException.class);
    }

    @Test
    @DisplayName("PAY-C03 RefundRequest 必须校验 reasonCode=INPATIENT_CANCEL 且关键字段非空")
    void refundRequestMustRequireInpatientCancelReasonCode() {
        assertThatThrownBy(() -> new BillingPort.RefundRequest(
                "PAY001", BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS01", "OTHER_REASON", "取消"
        )).isInstanceOf(DomainExceptions.ValidationException.class);

        assertThatThrownBy(() -> new BillingPort.RefundRequest(
                "", BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS01", BillingPort.REFUND_REASON_INPATIENT_CANCEL, "取消"
        )).isInstanceOf(DomainExceptions.ValidationException.class);
    }
}
