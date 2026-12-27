package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.integration.joint.JointRequestInterceptor;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.security.InternalHmacSigner;
import com.carelink.inpatient.infrastructure.security.InternalServiceGuardFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import feign.Feign;
import feign.Request;
import feign.Response;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectFactory;
import org.springframework.boot.autoconfigure.http.HttpMessageConverters;
import org.springframework.cloud.openfeign.support.SpringDecoder;
import org.springframework.cloud.openfeign.support.SpringEncoder;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 内部面 HMAC 可选模式：签名正确通过、篡改/过期/缺失拒绝、开关关兼容旧密钥头、
 * 沈组出站 Feign 签名与最终请求（method/path+query/body）一致可验。
 */
class InternalHmacGuardTest {

    private static final String SECRET = "hmac-test-secret-0123456789";
    private static final String SERVICE_ID = "inpatient-emr-service";
    private static final Instant NOW = Instant.parse("2026-12-27T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String PATH = "/internal/shen/v1/patients/10001/allergies";
    private static final String QUERY = "purpose=EXAM_DIAGNOSIS&registrationId=60001";

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    private InternalServiceGuardFilter hmacFilter() {
        return new InternalServiceGuardFilter(SECRET, true, false, true, 300, CLOCK, objectMapper);
    }

    private MockHttpServletRequest signedRequest(String method, String body, long timestamp) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, PATH);
        request.setQueryString(QUERY);
        request.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, SECRET);
        request.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_ID, SERVICE_ID);
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        if (body != null) {
            request.setContent(bytes);
            request.setContentType("application/json");
        }
        request.addHeader(InternalHmacSigner.HEADER_TIMESTAMP, Long.toString(timestamp));
        request.addHeader(InternalHmacSigner.HEADER_SIGNATURE, InternalHmacSigner.sign(
                SECRET, method, PATH + "?" + QUERY, timestamp, SERVICE_ID, bytes));
        return request;
    }

    private int run(InternalServiceGuardFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> chained.set(true);
        filter.doFilter(request, response, chain);
        return chained.get() ? 200 : response.getStatus();
    }

    @Test
    void validSignaturePassesForGetAndPostWithBodyReadableDownstream() throws Exception {
        assertThat(run(hmacFilter(), signedRequest("GET", null, NOW.getEpochSecond()))).isEqualTo(200);

        // POST 带 body：验签后下游仍能读到完整请求体
        String body = "{\"planId\":\"7001\"}";
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> downstreamBody = new AtomicReference<>();
        hmacFilter().doFilter(signedRequest("POST", body, NOW.getEpochSecond()), response,
                (req, res) -> downstreamBody.set(
                        new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8)));
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(downstreamBody.get()).isEqualTo(body);
    }

    @Test
    void tamperedBodyPathOrSignatureRejected() throws Exception {
        // body 被篡改（签名按原 body 计算）
        MockHttpServletRequest tamperedBody = signedRequest("POST", "{\"a\":1}", NOW.getEpochSecond());
        tamperedBody.setContent("{\"a\":2}".getBytes(StandardCharsets.UTF_8));
        assertThat(run(hmacFilter(), tamperedBody)).isEqualTo(401);

        // 查询串被篡改
        MockHttpServletRequest tamperedQuery = signedRequest("GET", null, NOW.getEpochSecond());
        tamperedQuery.setQueryString("purpose=PHARMACY_REVIEW&registrationId=60001");
        assertThat(run(hmacFilter(), tamperedQuery)).isEqualTo(401);

        // 签名值本身伪造
        MockHttpServletRequest forged = new MockHttpServletRequest("GET", PATH);
        forged.setQueryString(QUERY);
        forged.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, SECRET);
        forged.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_ID, SERVICE_ID);
        forged.addHeader(InternalHmacSigner.HEADER_TIMESTAMP, Long.toString(NOW.getEpochSecond()));
        forged.addHeader(InternalHmacSigner.HEADER_SIGNATURE, "sha256=" + "0".repeat(64));
        assertThat(run(hmacFilter(), forged)).isEqualTo(401);

        // serviceId 被替换（规范串绑定服务标识）
        MockHttpServletRequest swappedService = signedRequest("GET", null, NOW.getEpochSecond());
        swappedService.removeHeader(InternalServiceGuardFilter.HEADER_SERVICE_ID);
        swappedService.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_ID, "other-service");
        assertThat(run(hmacFilter(), swappedService)).isEqualTo(401);
    }

    @Test
    void expiredOrMissingTimestampAndSignatureRejected() throws Exception {
        // 超出 300 秒时间窗（过去与未来均拒绝，防重放）
        assertThat(run(hmacFilter(), signedRequest("GET", null, NOW.getEpochSecond() - 301)))
                .isEqualTo(401);
        assertThat(run(hmacFilter(), signedRequest("GET", null, NOW.getEpochSecond() + 301)))
                .isEqualTo(401);
        // 时间窗内边界通过
        assertThat(run(hmacFilter(), signedRequest("GET", null, NOW.getEpochSecond() - 300)))
                .isEqualTo(200);

        // 开关开启时仅旧密钥头（无签名）拒绝
        MockHttpServletRequest legacyOnly = new MockHttpServletRequest("GET", PATH);
        legacyOnly.setQueryString(QUERY);
        legacyOnly.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, SECRET);
        assertThat(run(hmacFilter(), legacyOnly)).isEqualTo(401);
    }

    @Test
    void hmacDisabledKeepsLegacySecretHeaderCompatibility() throws Exception {
        InternalServiceGuardFilter legacy = new InternalServiceGuardFilter(SECRET, true, objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", PATH);
        request.setQueryString(QUERY);
        request.addHeader(InternalServiceGuardFilter.HEADER_SERVICE_SECRET, SECRET);
        assertThat(run(legacy, request)).isEqualTo(200);
        // 开关关时错误签名头不影响旧联调
        request.addHeader(InternalHmacSigner.HEADER_SIGNATURE, "sha256=deadbeef");
        assertThat(run(legacy, request)).isEqualTo(200);
    }

    @Test
    void outboundFeignSignatureVerifiesAgainstFinalRequest() {
        AtomicReference<Request> captured = new AtomicReference<>();
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        ObjectFactory<HttpMessageConverters> converters = () ->
                new HttpMessageConverters(new MappingJackson2HttpMessageConverter(mapper));
        LiInternalFeignClient li = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(converters))
                .decoder(new SpringDecoder(converters))
                .requestInterceptor(new JointRequestInterceptor(SERVICE_ID, SECRET, CLOCK))
                .client((request, options) -> {
                    captured.set(request);
                    return Response.builder().status(200).reason("OK").request(request)
                            .headers(Map.of("Content-Type", java.util.List.of("application/json")))
                            .body(request.url().contains("stock-check")
                                            ? "{\"code\":200,\"message\":\"ok\",\"data\":{\"enough\":true,\"shortageItems\":[]}}"
                                            : "{\"code\":200,\"message\":\"ok\",\"data\":{\"items\":[],\"total\":0,\"page\":1,\"size\":20}}",
                                    StandardCharsets.UTF_8)
                            .build();
                })
                .target(LiInternalFeignClient.class, "http://li.internal");

        // GET 带查询串
        li.listMedicalTechnologies("CHECK", null, true, 1, 20);
        assertOutboundVerifies(captured.get());

        // POST 带 body
        li.checkStock(new com.carelink.inpatient.application.port.LiDrugPort
                .StockCheckRequest(java.util.List.of(
                        new com.carelink.inpatient.application.port.LiDrugPort
                                .StockCheckItem("5", new java.math.BigDecimal("2")))));
        assertOutboundVerifies(captured.get());
    }

    private void assertOutboundVerifies(Request request) {
        URI uri = URI.create(request.url());
        String pathWithQuery = uri.getRawPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        String timestamp = header(request, InternalHmacSigner.HEADER_TIMESTAMP);
        String signature = header(request, InternalHmacSigner.HEADER_SIGNATURE);
        assertThat(timestamp).isEqualTo(Long.toString(NOW.getEpochSecond()));
        assertThat(signature).startsWith("sha256=");
        assertThat(header(request, InternalServiceGuardFilter.HEADER_SERVICE_SECRET)).isEqualTo(SECRET);
        assertThat(InternalHmacSigner.verify(
                SECRET, request.httpMethod().name(), pathWithQuery, timestamp,
                header(request, InternalServiceGuardFilter.HEADER_SERVICE_ID),
                request.body(), signature, NOW.getEpochSecond(), 300)).isTrue();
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
