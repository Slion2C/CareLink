package com.carelink.inpatient.infrastructure.integration.port;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 公共模拟缴费防腐层，对接 PAY-C01、PAY-C02、PAY-C03、PAY-C04。
 * 支持住院结算 INPATIENT_SETTLEMENT 与三组联合门诊检查 EXAM_ORDER；
 * bizOrderNo 即业务批次号，payer 对应请求里的 userId，必须是患者或已授权代办账号。
 */
public interface BillingPort {

    String BIZ_TYPE_INPATIENT_SETTLEMENT = "INPATIENT_SETTLEMENT";
    String BIZ_TYPE_EXAM_ORDER = "EXAM_ORDER";
    String REFUND_REASON_INPATIENT_CANCEL = "INPATIENT_CANCEL";
    String REFUND_REASON_EXAM_CANCEL = "EXAM_CANCEL";
    String CLOSE_REASON_INPATIENT_CANCEL = "INPATIENT_CANCEL";
    String CLOSE_REASON_EXAM_CANCEL = "EXAM_CANCEL";

    PayOrderView createPayOrder(PaymentCreateRequest request, String idempotencyKey);

    /**
     * 兼容入口。幂等键由结算批次号确定性派生，重试不会换成新键。
     */
    default PayOrderView createPayOrder(PaymentCreateRequest request) {
        if (request == null) {
            throw new DomainExceptions.ValidationException("缴费请求不能为空");
        }
        return createPayOrder(request, IdempotencyKeys.fit(request.bizOrderNo()));
    }

    PayOrderStatusView queryPayOrder(String payOrderNo);

    RefundView refundPayOrder(RefundRequest request, String idempotencyKey);

    /**
     * 兼容入口。同一支付单的退款键固定为 {@code refund:} 加支付单号。
     */
    default RefundView refundPayOrder(RefundRequest request) {
        if (request == null || request.payOrderNo() == null || request.payOrderNo().isBlank()) {
            throw new DomainExceptions.ValidationException("退款请求不能为空");
        }
        return refundPayOrder(request, IdempotencyKeys.fit("refund:" + request.payOrderNo()));
    }

    ClosePayOrderView closePayOrder(ClosePayOrderRequest request, String idempotencyKey);

    /**
     * 兼容入口。同一支付单的关单键固定为 {@code close:} 加支付单号。
     */
    default ClosePayOrderView closePayOrder(ClosePayOrderRequest request) {
        if (request == null || request.payOrderNo() == null || request.payOrderNo().isBlank()) {
            throw new DomainExceptions.ValidationException("关单请求不能为空");
        }
        return closePayOrder(request, IdempotencyKeys.fit("close:" + request.payOrderNo()));
    }

    /**
     * 住院费用来源到 PAY-C01 itemType 的冻结映射。未知来源拒绝转换，避免误记成 OTHER。
     */
    static String mapSourceTypeToPayItemType(String sourceType) {
        if (sourceType == null || sourceType.isBlank()) {
            throw new DomainExceptions.ValidationException("费用来源类型不能为空");
        }
        return switch (sourceType) {
            case "BED_DAILY" -> "BED_FEE";
            // 护理服务推荐计费（NURSING_SERVICE）与按日护理费同归护理费，
            // 漏映射会让已提交费用永远建不出缴费单、出院门禁死锁。
            case "CARE_DAILY", "NURSING_SERVICE" -> "CARE_FEE";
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
        public PaymentItem {
            if (isBlank(sourceId) || isBlank(itemType) || isBlank(itemName)
                    || unitPrice == null || quantity == null || amount == null) {
                throw new DomainExceptions.ValidationException("缴费明细缺少必填字段");
            }
            if (!ITEM_TYPES.contains(itemType)) {
                throw new DomainExceptions.ValidationException(
                        "缴费明细类型必须是 BED_FEE、CARE_FEE、TREATMENT_FEE、OTHER、EXAM_FEE、LAB_FEE 或 DRUG_FEE");
            }
            if (unitPrice.signum() < 0) {
                throw new DomainExceptions.ValidationException("单价不能为负");
            }
            if (unitPrice.scale() > 2) {
                throw new DomainExceptions.ValidationException("单价最多两位小数");
            }
            if (quantity.signum() <= 0) {
                throw new DomainExceptions.ValidationException("数量必须大于 0");
            }
            if (quantity.scale() > 3) {
                throw new DomainExceptions.ValidationException("数量最多三位小数");
            }
            BigDecimal expected = unitPrice.multiply(quantity).setScale(2, RoundingMode.HALF_UP);
            if (amount.compareTo(expected) != 0) {
                throw new DomainExceptions.ValidationException("明细金额与单价乘数量不一致");
            }
        }

        private static final java.util.Set<String> ITEM_TYPES = java.util.Set.of(
                "BED_FEE", "CARE_FEE", "TREATMENT_FEE", "OTHER", "EXAM_FEE", "LAB_FEE", "DRUG_FEE"
        );

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
        }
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
            if (!BIZ_TYPE_INPATIENT_SETTLEMENT.equals(bizType) && !BIZ_TYPE_EXAM_ORDER.equals(bizType)) {
                throw new DomainExceptions.ValidationException(
                        "缴费 bizType 必须为 INPATIENT_SETTLEMENT 或 EXAM_ORDER");
            }
            if (items.isEmpty()) {
                throw new DomainExceptions.ValidationException("缴费明细至少一行");
            }
            java.util.Set<String> sourceIds = new java.util.HashSet<>();
            BigDecimal sum = BigDecimal.ZERO;
            for (PaymentItem item : items) {
                if (item == null) {
                    throw new DomainExceptions.ValidationException("缴费明细不能包含空行");
                }
                if (!sourceIds.add(item.sourceId())) {
                    throw new DomainExceptions.ValidationException("同一缴费单内 sourceId 不得重复: " + item.sourceId());
                }
                sum = sum.add(item.amount());
            }
            if (amount.compareTo(sum) != 0) {
                throw new DomainExceptions.ValidationException("缴费总额与明细合计不一致");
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
        public RefundRequest {
            if (isBlank(payOrderNo) || isBlank(bizType) || isBlank(bizOrderNo)) {
                throw new DomainExceptions.ValidationException("退款缺少支付单号、业务类型或批次号");
            }
            if (BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT.equals(bizType)) {
                if (!BillingPort.REFUND_REASON_INPATIENT_CANCEL.equals(reasonCode)) {
                    throw new DomainExceptions.ValidationException("住院撤销退款的 reasonCode 必须为 INPATIENT_CANCEL");
                }
            } else if (BillingPort.BIZ_TYPE_EXAM_ORDER.equals(bizType)) {
                if (!BillingPort.REFUND_REASON_EXAM_CANCEL.equals(reasonCode)) {
                    throw new DomainExceptions.ValidationException("门诊检查撤销退款的 reasonCode 必须为 EXAM_CANCEL");
                }
            } else {
                throw new DomainExceptions.ValidationException("退款 bizType 必须为 INPATIENT_SETTLEMENT 或 EXAM_ORDER");
            }
        }

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
        }
    }

    record RefundView(
            String refundNo,
            String payOrderNo,
            BigDecimal refundAmount,
            OffsetDateTime refundedAt,
            String status
    ) {
    }

    record ClosePayOrderRequest(
            String payOrderNo,
            String bizType,
            String bizOrderNo,
            String reasonCode
    ) {
        public ClosePayOrderRequest {
            if (isBlank(payOrderNo) || isBlank(bizType) || isBlank(bizOrderNo)) {
                throw new DomainExceptions.ValidationException("关单缺少支付单号、业务类型或批次号");
            }
            if (BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT.equals(bizType)) {
                if (!BillingPort.CLOSE_REASON_INPATIENT_CANCEL.equals(reasonCode)) {
                    throw new DomainExceptions.ValidationException("住院关单的 reasonCode 必须为 INPATIENT_CANCEL");
                }
            } else if (BillingPort.BIZ_TYPE_EXAM_ORDER.equals(bizType)) {
                if (!BillingPort.CLOSE_REASON_EXAM_CANCEL.equals(reasonCode)) {
                    throw new DomainExceptions.ValidationException("门诊检查关单的 reasonCode 必须为 EXAM_CANCEL");
                }
            } else {
                throw new DomainExceptions.ValidationException("关单 bizType 必须为 INPATIENT_SETTLEMENT 或 EXAM_ORDER");
            }
        }

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
        }
    }

    record ClosePayOrderView(
            String payOrderNo,
            String status,
            OffsetDateTime closedAt
    ) {
    }
}
