package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

/**
 * PAY-C01～04。
 */
@FeignClient(
        name = "carelink-pay-internal",
        contextId = "payInternal",
        url = "${carelink.pay-base-url}",
        configuration = JointFeignConfig.class
)
public interface PayInternalFeignClient {

    @PostMapping("/internal/v1/pay/orders")
    RemoteEnvelope<BillingPort.PayOrderView> createPayOrder(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody BillingPort.PaymentCreateRequest request
    );

    @GetMapping("/internal/v1/pay/orders/{payOrderNo}")
    RemoteEnvelope<BillingPort.PayOrderStatusView> queryPayOrder(@PathVariable("payOrderNo") String payOrderNo);

    @PostMapping("/internal/v1/pay/refunds")
    RemoteEnvelope<BillingPort.RefundView> refund(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody BillingPort.RefundRequest request
    );

    @PostMapping("/internal/v1/pay/orders/{payOrderNo}/close")
    RemoteEnvelope<BillingPort.ClosePayOrderView> closePayOrder(
            @PathVariable("payOrderNo") String payOrderNo,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody ClosePayOrderBody request
    );

    /** PAY-C04 请求体：payOrderNo 只在路径中，body 不再重复携带。 */
    record ClosePayOrderBody(String bizType, String bizOrderNo, String reasonCode) {
    }
}
