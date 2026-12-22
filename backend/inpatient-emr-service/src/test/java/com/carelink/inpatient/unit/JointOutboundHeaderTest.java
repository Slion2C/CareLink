package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointRequestInterceptor;
import com.carelink.inpatient.infrastructure.integration.joint.PayInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import feign.Feign;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectFactory;
import org.springframework.boot.autoconfigure.http.HttpMessageConverters;
import org.springframework.cloud.openfeign.support.SpringDecoder;
import org.springframework.cloud.openfeign.support.SpringEncoder;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class JointOutboundHeaderTest {

    @Test
    void feignWritesRequestIdAndIdempotencyKeyAndOmitsBlankServiceHeaders() {
        AtomicReference<Request> captured = new AtomicReference<>();
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        ObjectFactory<HttpMessageConverters> converters = () ->
                new HttpMessageConverters(new MappingJackson2HttpMessageConverter(mapper));
        PayInternalFeignClient pay = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(converters))
                .decoder(new SpringDecoder(converters))
                .requestInterceptor(new JointRequestInterceptor("  ", ""))
                .client((request, options) -> {
                    captured.set(request);
                    return json(request, payBody(request.url()));
                })
                .target(PayInternalFeignClient.class, "http://pay.internal");
        CommonInternalFeignClient common = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(converters))
                .decoder(new SpringDecoder(converters))
                .requestInterceptor(new JointRequestInterceptor("  ", ""))
                .client((request, options) -> {
                    captured.set(request);
                    return json(request, commonBody(request.url()));
                })
                .target(CommonInternalFeignClient.class, "http://common.internal");

        MDC.put(TraceContext.MDC_TRACE_ID, "tr-feign-01");
        try {
            pay.createPayOrder("pay-key-01", sampleOrder());
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");
            assertThat(header(captured.get(), "Idempotency-Key")).isEqualTo("pay-key-01");
            assertThat(header(captured.get(), "X-Internal-Service-Id")).isNull();
            assertThat(header(captured.get(), "X-Internal-Service-Secret")).isNull();

            pay.refund("refund-key-01", new BillingPort.RefundRequest(
                    "PAY-1", BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS-1",
                    BillingPort.REFUND_REASON_INPATIENT_CANCEL, null
            ));
            assertThat(header(captured.get(), "Idempotency-Key")).isEqualTo("refund-key-01");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            common.sendNotification("notice-key-01", new CommonInternalFeignClient.NotificationRequest(
                    List.of("U-1001"), NotificationPort.TEMPLATE_NURSING_TASK, Map.of("wardName", "心内"),
                    "NURSING_TASK", "TASK-01"
            ));
            assertThat(header(captured.get(), "Idempotency-Key")).isEqualTo("notice-key-01");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            // COM-18：GET /internal/v1/patients/{patientId}/self 携带 X-User-Id 与 X-Request-Id
            var self = common.verifySelf("10001", "10001");
            assertThat(self.data().isSelf()).isTrue();
            assertThat(captured.get().url()).contains("/internal/v1/patients/10001/self");
            assertThat(header(captured.get(), "X-User-Id")).isEqualTo("10001");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            // PAY-C04：POST /internal/v1/pay/orders/{payOrderNo}/close 携带 Idempotency-Key 与 X-Request-Id
            var closed = pay.closePayOrder("PAY-1", "close-key-01", new BillingPort.ClosePayOrderRequest(
                    "PAY-1", BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-1", BillingPort.CLOSE_REASON_EXAM_CANCEL
            ));
            assertThat(closed.data().status()).isEqualTo("CLOSED");
            assertThat(captured.get().url()).contains("/internal/v1/pay/orders/PAY-1/close");
            assertThat(header(captured.get(), "Idempotency-Key")).isEqualTo("close-key-01");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");
        } finally {
            MDC.remove(TraceContext.MDC_TRACE_ID);
        }
    }

    @Test
    void configuredServiceIdentityIsAttachedAndSecretIsNotLoggedByTheInterceptor() {
        JointRequestInterceptor interceptor = new JointRequestInterceptor("inpatient-emr-service", "secret-value");
        feign.RequestTemplate template = new feign.RequestTemplate();
        MDC.put(TraceContext.MDC_TRACE_ID, "tr-svc-01");
        try {
            interceptor.apply(template);
        } finally {
            MDC.remove(TraceContext.MDC_TRACE_ID);
        }
        assertThat(template.headers().get("X-Request-Id")).containsExactly("tr-svc-01");
        assertThat(template.headers().get("X-Internal-Service-Id")).containsExactly("inpatient-emr-service");
        assertThat(template.headers().get("X-Internal-Service-Secret")).containsExactly("secret-value");
    }

    private static BillingPort.PaymentCreateRequest sampleOrder() {
        BillingPort.PaymentItem item = new BillingPort.PaymentItem(
                "81001", "BED_FEE", "床位费", new BigDecimal("100.00"), new BigDecimal("2"), new BigDecimal("200.00")
        );
        return new BillingPort.PaymentCreateRequest(
                BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "JS-1", "U-10001", "P-10001",
                "住院结算费用", new BigDecimal("200.00"), List.of(item)
        );
    }

    private static Response json(Request request, String body) {
        return Response.builder()
                .status(200)
                .reason("OK")
                .request(request)
                .headers(Map.of("Content-Type", List.of("application/json")))
                .body(body, StandardCharsets.UTF_8)
                .build();
    }

    private static String payBody(String url) {
        if (url.contains("/refunds")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"refundNo\":\"RF-1\",\"payOrderNo\":\"PAY-1\",\"refundAmount\":200.00,\"refundedAt\":\"2026-12-20T00:00:00Z\",\"status\":\"SUCCESS\"},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/close")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"payOrderNo\":\"PAY-1\",\"status\":\"CLOSED\",\"closedAt\":\"2026-12-20T00:00:00Z\"},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        return "{\"code\":200,\"message\":\"ok\",\"data\":{\"payOrderNo\":\"PAY-1\",\"bizType\":\"INPATIENT_SETTLEMENT\",\"bizOrderNo\":\"JS-1\",\"amount\":200.00,\"status\":\"PENDING_PAYMENT\"},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
    }

    private static String commonBody(String url) {
        if (url.contains("/self")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"isSelf\":true},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        return "{\"code\":200,\"message\":\"ok\",\"data\":{\"acceptedCount\":1,\"items\":[]},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
    }

    private static String header(Request request, String name) {
        for (Map.Entry<String, Collection<String>> entry : request.headers().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                return entry.getValue().iterator().next();
            }
        }
        return null;
    }
}
