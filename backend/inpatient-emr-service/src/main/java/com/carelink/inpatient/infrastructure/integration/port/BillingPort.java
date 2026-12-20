package com.carelink.inpatient.infrastructure.integration.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 公共模拟缴费防腐层，对接 PAY-C01、PAY-C02、PAY-C03。
 * bizOrderNo 即住院结算批次号。payer 对应请求里的 userId，必须是患者或已授权代办账号。
 */
public interface BillingPort {

    String BIZ_TYPE_INPATIENT_SETTLEMENT = "INPATIENT_SETTLEMENT";
    String REFUND_REASON_INPATIENT_CANCEL = "INPATIENT_CANCEL";

    PayOrderView createPayOrder(PaymentCreateRequest request);

    PayOrderStatusView queryPayOrder(String payOrderNo);

    RefundView refundPayOrder(RefundRequest request);

    /**
     * 住院费用来源到 PAY-C01 itemType 的冻结映射。未知来源拒绝转换，避免误记成 OTHER。
     */
    static String mapSourceTypeToPayItemType(String sourceType) {
        if (sourceType == null || sourceType.isBlank()) {
            throw new DomainExceptions.ValidationException("费用来源类型不能为空");
        }
        return switch (sourceType) {
            case "BED_DAILY" -> "BED_FEE";
            case "CARE_DAILY" -> "CARE_FEE";
            case "ORDER_ITEM", "EXECUTION", "PROCEDURE" -> "TREATMENT_FEE";
            case "OTHER" -> "OTHER";
            default -> throw new DomainExceptions.ValidationException("未知费用来源类型: " + sourceType);
        };
    }

    record PaymentItem(
            String sourceId,
            String itemType,
            String itemName,
            BigDecimal unitPrice,
            BigDecimal quantity,
            BigDecimal amount
    ) {
    }

    record PaymentCreateRequest(
            String bizType,
            String bizOrderNo,
            String userId,
            String patientId,
            String title,
            BigDecimal amount,
            List<PaymentItem> items
    ) {
        public PaymentCreateRequest {
            if (isBlank(bizType) || isBlank(bizOrderNo) || isBlank(userId) || isBlank(patientId)
                    || isBlank(title) || amount == null || items == null) {
                throw new DomainExceptions.ValidationException("缴费建单缺少必填字段或金额");
            }
            if (amount.signum() <= 0) {
                throw new DomainExceptions.ValidationException("缴费金额必须为正数");
            }
            items = List.copyOf(items);
        }

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
        }
    }

    record PayOrderView(
            String payOrderNo,
            String bizType,
            String bizOrderNo,
            BigDecimal amount,
            String status
    ) {
    }

    record PayOrderStatusView(
            String payOrderNo,
            String bizType,
            String bizOrderNo,
            String patientId,
            BigDecimal amount,
            BigDecimal paidAmount,
            BigDecimal refundedAmount,
            String status,
            OffsetDateTime paidAt,
            String transactionNo,
            String refundNo
    ) {
    }

    record RefundRequest(
            String payOrderNo,
            String bizType,
            String bizOrderNo,
            String reasonCode,
            String reason
    ) {
    }

    record RefundView(
            String refundNo,
            String payOrderNo,
            BigDecimal refundAmount,
            OffsetDateTime refundedAt,
            String status
    ) {
    }
}
