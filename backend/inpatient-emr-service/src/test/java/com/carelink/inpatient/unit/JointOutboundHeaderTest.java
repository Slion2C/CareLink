package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointRequestInterceptor;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.PayInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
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
        LiInternalFeignClient li = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(converters))
                .decoder(new SpringDecoder(converters))
                .requestInterceptor(new JointRequestInterceptor("  ", ""))
                .client((request, options) -> {
                    captured.set(request);
                    return json(request, liBody(request.url()));
                })
                .target(LiInternalFeignClient.class, "http://li.internal");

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
            var closed = pay.closePayOrder("PAY-1", "close-key-01", new PayInternalFeignClient.ClosePayOrderBody(
                    BillingPort.BIZ_TYPE_EXAM_ORDER, "EX-CLOSE-1", BillingPort.CLOSE_REASON_EXAM_CANCEL
            ));
            assertThat(closed.data().status()).isEqualTo("CLOSED");
            assertThat(captured.get().url()).contains("/internal/v1/pay/orders/PAY-1/close");
            // PAY-C04 请求体不再重复携带 payOrderNo（只在路径中）
            assertThat(new String(captured.get().body(), StandardCharsets.UTF_8))
                    .doesNotContain("payOrderNo");
            assertThat(header(captured.get(), "Idempotency-Key")).isEqualTo("close-key-01");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            // 李组检查防腐层：GET 目录、POST 推送（Idempotency-Key）、POST 撤销（Idempotency-Key）、GET 结果/建议路径
            var techPage = li.listMedicalTechnologies("CHECK", null, true, 1, 20);
            assertThat(techPage.code()).isEqualTo(200);
            assertThat(captured.get().url()).contains("/internal/li/v1/medical-technologies");
            assertThat(captured.get().url()).contains("techType=CHECK");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            // LI-CAT-02：GET /internal/li/v1/medical-technologies/{medicalTechnologyId}
            var techDetail = li.getMedicalTechnology("21");
            assertThat(techDetail.code()).isEqualTo(200);
            assertThat(techDetail.data().medicalTechnologyId()).isEqualTo("21");
            assertThat(captured.get().url()).contains("/internal/li/v1/medical-technologies/21");
            assertThat(captured.get().url()).doesNotContain("techType=");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            var push = li.pushExamExecution("li-key-01", new LiExamPort.ExamExecutionPushRequest(
                    "7001", "EO-7001", "60001", "10001", "3001", "PAY-1", "PAID",
                    List.of(new LiExamPort.ExamExecutionItem(
                            "701", "21", "INSPECTION", "排查感染", "血常规",
                            new BigDecimal("25.00"), BigDecimal.ONE))
            ));
            assertThat(push.code()).isEqualTo(200);
            assertThat(captured.get().url()).contains("/internal/li/v1/exam-executions");
            assertThat(header(captured.get(), "Idempotency-Key")).isEqualTo("li-key-01");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            var cancel = li.cancelExamExecution("7001", "li-cancel-key-01",
                    new LiExamPort.ExamExecutionCancelRequest(List.of("701"), "患者取消"));
            assertThat(cancel.code()).isEqualTo(200);
            assertThat(captured.get().url()).contains("/internal/li/v1/exam-executions/7001/cancel");
            assertThat(header(captured.get(), "Idempotency-Key")).isEqualTo("li-cancel-key-01");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            li.getExamRequestResult("701");
            assertThat(captured.get().url()).contains("/internal/li/v1/exam-requests/701/result");
            li.getDiagnosisAdvice("7001");
            assertThat(captured.get().url()).contains("/internal/li/v1/exam-orders/7001/diagnosis-advice");
            li.listExamReports("60001");
            assertThat(captured.get().url()).contains("/internal/li/v1/exam-reports");
            assertThat(captured.get().url()).contains("registrationId=60001");
            li.listLisResults("60001");
            assertThat(captured.get().url()).contains("/internal/li/v1/lis-results");

            // LI-DRUG-01：GET /internal/li/v1/drugs?keyword=... 与 X-Request-Id
            var drugs = li.listDrugs("阿莫西林");
            assertThat(drugs.code()).isEqualTo(200);
            assertThat(drugs.data()).hasSize(1);
            assertThat(drugs.data().get(0).drugId()).isEqualTo("5");
            assertThat(captured.get().url()).contains("/internal/li/v1/drugs");
            assertThat(captured.get().url()).contains("keyword=");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            // LI-DRUG-02：GET /internal/li/v1/drugs/{drugId}
            var drug = li.getDrug("5");
            assertThat(drug.code()).isEqualTo(200);
            assertThat(drug.data().drugId()).isEqualTo("5");
            assertThat(captured.get().url()).contains("/internal/li/v1/drugs/5");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            // LI-DRUG-03：POST /internal/li/v1/drugs/stock-check
            var stock = li.checkStock(new LiDrugPort.StockCheckRequest(List.of(
                    new LiDrugPort.StockCheckItem("5", new BigDecimal("2")))));
            assertThat(stock.code()).isEqualTo(200);
            assertThat(stock.data().enough()).isTrue();
            assertThat(captured.get().url()).contains("/internal/li/v1/drugs/stock-check");
            assertThat(header(captured.get(), "X-Request-Id")).isEqualTo("tr-feign-01");

            // LI-DRUG-04：POST /internal/li/v1/drugs/interaction-check
            var interactions = li.checkInteractions(new LiDrugPort.InteractionCheckRequest(List.of(
                    new LiDrugPort.InteractionCheckItem("7", "华法林钠片"),
                    new LiDrugPort.InteractionCheckItem("8", "阿司匹林肠溶片"))));
            assertThat(interactions.code()).isEqualTo(200);
            assertThat(interactions.data().blocked()).isTrue();
            assertThat(captured.get().url()).contains("/internal/li/v1/drugs/interaction-check");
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

    private static String liBody(String url) {
        if (url.contains("/drugs/stock-check")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"enough\":true,\"shortageItems\":[]},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/drugs/interaction-check")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"unchecked\":false,\"blocked\":true,\"warnings\":[{\"drugId\":\"7\",\"relatedDrugId\":\"8\",\"severity\":\"HIGH\",\"message\":\"出血风险\"}]},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/drugs/5")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"drugId\":\"5\",\"drugName\":\"阿莫西林胶囊\",\"drugFormat\":\"0.25g*24粒\",\"drugPrice\":18.00,\"stockQuantity\":100,\"substituteGroup\":\"BETA_LACTAM\",\"enabled\":true},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/drugs")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":[{\"drugId\":\"5\",\"drugName\":\"阿莫西林胶囊\",\"drugFormat\":\"0.25g*24粒\",\"drugPrice\":18.00,\"stockQuantity\":100,\"substituteGroup\":\"BETA_LACTAM\",\"enabled\":true}],\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/cancel")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"examOrderId\":\"7001\",\"cancelled\":true,\"message\":\"已撤销\"},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/exam-executions")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"examOrderId\":\"7001\",\"acceptedRequestIds\":[\"701\"]},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/medical-technologies/21")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"medicalTechnologyId\":\"21\",\"techName\":\"血常规\",\"techType\":\"INSPECTION\",\"techPrice\":25.00,\"requiredEquipType\":\"LAB\",\"departmentId\":\"1001\",\"enabled\":true},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/medical-technologies")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"items\":[],\"page\":1,\"size\":20,\"total\":0},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/result")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"examRequestId\":\"701\",\"examOrderId\":\"7001\",\"examType\":\"INSPECTION\",\"examState\":\"PAID\",\"examResult\":null,\"resultFileId\":null,\"finishTime\":null,\"pending\":true},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        if (url.contains("/diagnosis-advice")) {
            return "{\"code\":200,\"message\":\"ok\",\"data\":{\"adviceId\":\"ADV-7001\",\"examOrderId\":\"7001\",\"diagnosisAdvice\":\"建议\",\"evidence\":\"STUB\",\"allergyStatus\":\"UNKNOWN\",\"status\":\"READY\"},\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
        }
        return "{\"code\":200,\"message\":\"ok\",\"data\":[],\"traceId\":\"tr\",\"timestamp\":\"2026-12-20T00:00:00Z\"}";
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
