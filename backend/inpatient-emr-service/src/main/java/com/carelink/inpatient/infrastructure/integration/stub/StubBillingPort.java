package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按 (bizType, bizOrderNo) 幂等。同内容返回原单，金额、明细、患者或付款人变化返回 50008。
 * 内容指纹是字段分开的不可变对象，不用分隔符拼接，避免标题里的竖线造成碰撞。
 * <p>
 * 缴费单号由 (bizType, bizOrderNo) 确定性派生（SHA-256 前 24 位十六进制），
 * 不用内存自增序列：进程重启后序列重置会重新生成已被已出院患者占用的
 * PAY-1，回填 inpatient_discharge.pay_order_no 撞唯一键死锁。批次号本身
 * 全局唯一（住院结算为雪花批次号、检查为检查单号），派生单号随之全局
 * 唯一；同批次跨重启重试仍得到同一单号，不重复建单、不撞唯一键。
 * 单号长 28 位，不超过 pay_order_no 的 VARCHAR(32)，退款号 RF- 前缀后
 * 31 位同样不超列宽。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubBillingPort implements BillingPort {

    private final ConcurrentHashMap<String, Order> byBatch = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Order> byPayOrderNo = new ConcurrentHashMap<>();
    private final java.util.Set<String> failNextRefundPayOrderNos = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Override
    public PayOrderView createPayOrder(PaymentCreateRequest request, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        String batchKey = batchKey(request.bizType(), request.bizOrderNo());
        ChargeFingerprint fingerprint = fingerprint(request);
        Order existing = byBatch.get(batchKey);
        if (existing != null) {
            return replay(existing, fingerprint);
        }
        Order created = new Order(request, fingerprint, payOrderNoFor(request.bizType(), request.bizOrderNo()));
        Order raced = byBatch.putIfAbsent(batchKey, created);
        if (raced != null) {
            return replay(raced, fingerprint);
        }
        Order payRaced = byPayOrderNo.putIfAbsent(created.payOrderNo, created);
        if (payRaced != null && payRaced != created) {
            // 理论上的哈希碰撞：宁可业务冲突报错，也不能覆盖另一批次的单据索引。
            byBatch.remove(batchKey, created);
            throw new DomainExceptions.StateConflictException("缴费单号冲突，请稍后重试");
        }
        synchronized (created) {
            return created.view();
        }
    }

    @Override
    public PayOrderStatusView queryPayOrder(String payOrderNo) {
        Order order = require(payOrderNo);
        synchronized (order) {
            return order.statusView();
        }
    }

    @Override
    public RefundView refundPayOrder(RefundRequest request, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        Order order = byBatch.get(batchKey(request.bizType(), request.bizOrderNo()));
        if (order == null || !order.payOrderNo.equals(request.payOrderNo())) {
            throw new DomainExceptions.ResourceNotFoundException("支付单不存在或不属于该批次");
        }
        synchronized (order) {
            if (order.refund != null) {
                return order.refund;
            }
            if (failNextRefundPayOrderNos.remove(order.payOrderNo)) {
                throw new DomainExceptions.ExternalServiceException("退款服务暂不可用（测试模拟）");
            }
            if (!"PAID".equals(order.status)) {
                throw new DomainExceptions.StateConflictException("只有已支付订单可以退款");
            }
            order.status = "REFUNDED";
            order.refundedAmount = order.paidAmount;
            order.refund = new RefundView(
                    "RF-" + order.payOrderNo,
                    order.payOrderNo,
                    order.paidAmount,
                    OffsetDateTime.now(ZoneOffset.UTC),
                    "SUCCESS"
            );
            return order.refund;
        }
    }

    @Override
    public ClosePayOrderView closePayOrder(ClosePayOrderRequest request, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        Order order = byPayOrderNo.get(request.payOrderNo());
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("支付单不存在: " + request.payOrderNo());
        }
        CloseFingerprint fingerprint = new CloseFingerprint(
                request.payOrderNo(), request.bizType(), request.bizOrderNo(), request.reasonCode()
        );
        synchronized (order) {
            if (order.closeView != null) {
                if (order.closeFingerprint.equals(fingerprint)) {
                    return order.closeView;
                }
                if (idempotencyKey.equals(order.closeKey)) {
                    throw new DomainExceptions.IdempotencyConflictException("关单幂等键复用但请求体不一致");
                }
                throw new DomainExceptions.StateConflictException("支付单已关闭，不能变更关单请求");
            }
            if (!order.request.bizType().equals(request.bizType())
                    || !order.request.bizOrderNo().equals(request.bizOrderNo())) {
                throw new DomainExceptions.ResourceNotFoundException("支付单不存在或不属于该批次");
            }
            if (!"PENDING_PAYMENT".equals(order.status)) {
                throw new DomainExceptions.StateConflictException("只有待支付订单可以关闭");
            }
            order.status = "CLOSED";
            order.closeView = new ClosePayOrderView(
                    order.payOrderNo,
                    "CLOSED",
                    OffsetDateTime.now(ZoneOffset.UTC)
            );
            order.closeFingerprint = fingerprint;
            order.closeKey = idempotencyKey;
            return order.closeView;
        }
    }

    /**
     * 测试辅助：让指定支付单的下一次退款调用抛出外部依赖不可用（424），验证撤销 STOPPED 后重试。
     */
    public void failNextRefundOnce(String payOrderNo) {
        require(payOrderNo);
        failNextRefundPayOrderNos.add(payOrderNo);
    }

    public void markPaid(String payOrderNo) {
        Order order = require(payOrderNo);
        synchronized (order) {
            if ("REFUNDED".equals(order.status)) {
                throw new DomainExceptions.StateConflictException("已退款订单不能再次标记支付");
            }
            if ("CLOSED".equals(order.status)) {
                throw new DomainExceptions.StateConflictException("已关闭订单不能标记支付");
            }
            order.status = "PAID";
            order.paidAmount = order.request.amount();
            order.paidAt = OffsetDateTime.now(ZoneOffset.UTC);
        }
    }

    private PayOrderView replay(Order order, ChargeFingerprint fingerprint) {
        synchronized (order) {
            if (!order.fingerprint.equals(fingerprint)) {
                throw new DomainExceptions.IdempotencyConflictException("同一结算批次的金额、明细、患者或付款人发生变化");
            }
            return order.view();
        }
    }

    private Order require(String payOrderNo) {
        Order order = byPayOrderNo.get(payOrderNo);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("支付单不存在: " + payOrderNo);
        }
        return order;
    }

    private static String batchKey(String bizType, String bizOrderNo) {
        return bizType + "\n" + bizOrderNo;
    }

    static String payOrderNoFor(String bizType, String bizOrderNo) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(batchKey(bizType, bizOrderNo).getBytes(StandardCharsets.UTF_8));
            return "PAY-" + HexFormat.of().withUpperCase().formatHex(digest).substring(0, 24);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static ChargeFingerprint fingerprint(PaymentCreateRequest request) {
        List<LineFingerprint> lines = new ArrayList<>();
        for (PaymentItem item : request.items()) {
            lines.add(new LineFingerprint(
                    item.sourceId(),
                    item.itemType(),
                    item.itemName(),
                    canon(item.unitPrice()),
                    canon(item.quantity()),
                    canon(item.amount())
            ));
        }
        return new ChargeFingerprint(
                request.userId(),
                request.patientId(),
                request.title(),
                canon(request.amount()),
                List.copyOf(lines)
        );
    }

    private static String canon(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private record ChargeFingerprint(
            String userId,
            String patientId,
            String title,
            String amount,
            List<LineFingerprint> items
    ) {
    }

    private record LineFingerprint(
            String sourceId,
            String itemType,
            String itemName,
            String unitPrice,
            String quantity,
            String amount
    ) {
    }

    private record CloseFingerprint(
            String payOrderNo,
            String bizType,
            String bizOrderNo,
            String reasonCode
    ) {
    }

    private static final class Order {
        private final PaymentCreateRequest request;
        private final ChargeFingerprint fingerprint;
        private final String payOrderNo;
        private String status = "PENDING_PAYMENT";
        private BigDecimal paidAmount = BigDecimal.ZERO.setScale(2);
        private BigDecimal refundedAmount = BigDecimal.ZERO.setScale(2);
        private OffsetDateTime paidAt;
        private RefundView refund;
        private ClosePayOrderView closeView;
        private CloseFingerprint closeFingerprint;
        private String closeKey;

        private Order(PaymentCreateRequest request, ChargeFingerprint fingerprint, String payOrderNo) {
            this.request = request;
            this.fingerprint = fingerprint;
            this.payOrderNo = payOrderNo;
        }

        private PayOrderView view() {
            return new PayOrderView(payOrderNo, request.bizType(), request.bizOrderNo(), request.amount(), status);
        }

        private PayOrderStatusView statusView() {
            return new PayOrderStatusView(
                    payOrderNo,
                    request.bizType(),
                    request.bizOrderNo(),
                    request.patientId(),
                    request.amount(),
                    paidAmount,
                    refundedAmount,
                    status,
                    paidAt,
                    "PAID".equals(status) || "REFUNDED".equals(status) ? "TX-" + payOrderNo : null,
                    refund == null ? null : refund.refundNo()
            );
        }
    }
}
