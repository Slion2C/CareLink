package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "joint")
public class JointBillingAdapter implements BillingPort {

    private final PayInternalFeignClient pay;

    public JointBillingAdapter(PayInternalFeignClient pay) {
        this.pay = pay;
    }

    @Override
    public PayOrderView createPayOrder(PaymentCreateRequest request, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        RemoteEnvelope<PayOrderView> envelope = pay.createPayOrder(idempotencyKey, request);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public PayOrderStatusView queryPayOrder(String payOrderNo) {
        RemoteEnvelope<PayOrderStatusView> envelope = pay.queryPayOrder(payOrderNo);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public RefundView refundPayOrder(RefundRequest request, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        RemoteEnvelope<RefundView> envelope = pay.refund(idempotencyKey, request);
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }

    @Override
    public ClosePayOrderView closePayOrder(ClosePayOrderRequest request, String idempotencyKey) {
        IdempotencyKeys.requireValid(idempotencyKey);
        RemoteEnvelope<ClosePayOrderView> envelope = pay.closePayOrder(
                request.payOrderNo(), idempotencyKey,
                new PayInternalFeignClient.ClosePayOrderBody(
                        request.bizType(), request.bizOrderNo(), request.reasonCode()));
        return JointErrorMapper.unwrap(envelope.code(), envelope.message(), envelope.data());
    }
}
