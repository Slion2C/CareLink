package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.integration.joint.CommonInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointFeignConfig;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.LiJointFeignConfig;
import com.carelink.inpatient.infrastructure.integration.joint.RegistrationInternalFeignClient;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import feign.Client;
import feign.Feign;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.support.SpringDecoder;
import org.springframework.cloud.openfeign.support.SpringEncoder;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.boot.autoconfigure.http.HttpMessageConverters;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 必修 C-6 出站 HTTP 契约测试：真实 Feign 管线（SpringMvcContract 路径/参数映射 +
 * JointRequestInterceptor 头部注入 + Jackson 编解码），仅传输层用捕获型 Client
 * 替代 TCP socket——云机沙箱对 127.0.0.1 本地 HTTP 连接需人工确认/会重置，
 * WireMock/MockWebServer 同样要 bind loopback，故用此方案实际跑绿；
 * 断言对象是最终发出的 method/url/headers/body，与真实 HTTP 请求一致。
 * 覆盖：余/李 X-Service-Token 分流不串、X-Actor-User-Id、patientId 必传参数。
 */
class JointHttpContractTest {

    /** 捕获最终请求并返回罐装信封响应（按路径区分 data 形状）。 */
    private static final class CapturingClient implements Client {
        private final List<Request> requests = new ArrayList<>();

        @Override
        public Response execute(Request request, Request.Options options) {
            requests.add(request);
            String url = request.url();
            String data = "null";
            if (url.contains("/summary")) {
                data = "{\"registrationId\":\"60001\",\"patientId\":\"100060001\",\"doctorId\":\"3001\","
                        + "\"departmentId\":\"10\",\"visitDate\":\"2026-12-27\",\"status\":\"RESERVED\"}";
            } else if (url.contains("/check-in") || url.contains("/visit-complete")) {
                data = "{\"registrationId\":\"60001\",\"patientId\":\"100060001\",\"doctorId\":\"3001\","
                        + "\"status\":\"CHECKED_IN\",\"queueNo\":1}";
            } else if (url.contains("/internal/v1/registration/orders")) {
                data = "{\"items\":[],\"page\":1,\"size\":100,\"total\":0}";
            } else if (url.contains("/patients/")) {
                data = "{\"patientId\":\"100060001\"}";
            } else if (url.contains("/medical-technologies")) {
                data = "{\"items\":[{\"medicalTechnologyId\":\"21\",\"techName\":\"血常规\","
                        + "\"techType\":\"INSPECTION\",\"techPrice\":25.00,\"departmentId\":\"201\","
                        + "\"enabled\":true}],\"page\":1,\"size\":20,\"total\":1}";
            } else if (url.contains("/exam-executions") && url.contains("/cancel")) {
                data = "{\"examOrderId\":\"E1\",\"cancelled\":true,"
                        + "\"stoppedRequestIds\":[\"R1\"],\"status\":\"STOPPED\"}";
            } else if (url.contains("/exam-executions")) {
                data = "{\"examOrderId\":\"E1\",\"acceptedRequestIds\":[\"R1\"]}";
            } else if (url.contains("/exam-reports") || url.contains("/lis-results")) {
                data = "[]";
            } else if (url.contains("/drugs/stock-check")) {
                data = "{\"enough\":true,\"shortageItems\":[]}";
            } else if (url.contains("/drugs")) {
                data = "[]";
            }
            String body = "{\"code\":200,\"message\":\"ok\",\"data\":" + data
                    + ",\"traceId\":\"t\",\"timestamp\":\"2026-12-27T00:00:00Z\"}";
            return Response.builder()
                    .status(200)
                    .reason("OK")
                    .request(request)
                    .headers(Map.of("Content-Type", List.of("application/json")))
                    .body(body, StandardCharsets.UTF_8)
                    .build();
        }

        private Request last() {
            return requests.get(requests.size() - 1);
        }
    }

    private CapturingClient yuTransport;
    private CapturingClient liTransport;
    private RegistrationInternalFeignClient registration;
    private CommonInternalFeignClient common;
    private LiInternalFeignClient li;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        HttpMessageConverters converters =
                new HttpMessageConverters(new MappingJackson2HttpMessageConverter(mapper));
        yuTransport = new CapturingClient();
        liTransport = new CapturingClient();
        // 余组客户端走 JointFeignConfig（yu-service-token），李组走 LiJointFeignConfig（li-service-token）
        var yuInterceptor = new JointFeignConfig()
                .jointRequestInterceptor("shen-inpatient", "internal-secret", "yu-token");
        var liInterceptor = new LiJointFeignConfig()
                .liRequestInterceptor("shen-inpatient", "internal-secret", "li-catalog-token", "li-exam-token");
        registration = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(() -> converters))
                .decoder(new SpringDecoder(() -> converters))
                .requestInterceptor(yuInterceptor)
                .client(yuTransport)
                .target(RegistrationInternalFeignClient.class, "http://yu.internal");
        common = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(() -> converters))
                .decoder(new SpringDecoder(() -> converters))
                .requestInterceptor(yuInterceptor)
                .client(yuTransport)
                .target(CommonInternalFeignClient.class, "http://yu.internal");
        li = Feign.builder()
                .contract(new SpringMvcContract())
                .encoder(new SpringEncoder(() -> converters))
                .decoder(new SpringDecoder(() -> converters))
                .requestInterceptor(liInterceptor)
                .client(liTransport)
                .target(LiInternalFeignClient.class, "http://li.internal");
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static String header(Request request, String name) {
        Collection<String> values = request.headers().get(name);
        return values == null || values.isEmpty() ? null : values.iterator().next();
    }

    @Test
    void summaryCarriesPatientIdAndYuToken() {
        var envelope = registration.summary("60001", "100060001");
        assertThat(envelope.data().patientId()).isEqualTo("100060001");
        Request request = yuTransport.last();
        assertThat(request.httpMethod()).isEqualTo(Request.HttpMethod.GET);
        assertThat(request.url()).isEqualTo(
                "http://yu.internal/internal/v1/registration/orders/60001/summary?patientId=100060001");
        assertThat(header(request, "X-Service-Token")).isEqualTo("yu-token");
        assertThat(header(request, "X-Internal-Service-Id")).isEqualTo("shen-inpatient");
    }

    @Test
    void checkInCarriesActorHeaderIdempotencyKeyAndOperatorBody() {
        registration.checkInOrder("60001", "shen-check-in-60001", "90001",
                new RegistrationInternalFeignClient.OperatorRequest("3001", null));
        Request request = yuTransport.last();
        assertThat(request.httpMethod()).isEqualTo(Request.HttpMethod.POST);
        assertThat(request.url()).isEqualTo("http://yu.internal/internal/v1/registration/orders/60001/check-in");
        assertThat(header(request, "X-Service-Token")).isEqualTo("yu-token");
        assertThat(header(request, "X-Actor-User-Id")).isEqualTo("90001");
        assertThat(header(request, "Idempotency-Key")).isEqualTo("shen-check-in-60001");
        assertThat(new String(request.body(), StandardCharsets.UTF_8)).contains("\"operatorId\":\"3001\"");
    }

    @Test
    void ordersQueryCarriesPatientDoctorAndVisitDate() {
        LocalDate today = LocalDate.of(2026, 12, 27);
        registration.orders("100060001", "3001", today, today, today, null, 1, 100);
        Request request = yuTransport.last();
        assertThat(request.url()).startsWith("http://yu.internal/internal/v1/registration/orders?")
                .contains("patientId=100060001")
                .contains("doctorId=3001")
                .contains("visitDate=2026-12-27");
        assertThat(header(request, "X-Service-Token")).isEqualTo("yu-token");
    }

    @Test
    void patientBasicAutoFillsActorHeaderFromLoginContext() {
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(
                new AuthenticatedActor("90001", "demo_resident",
                        Set.of(RoleCode.RESIDENT), Set.of("W01"), "3001", "JWT")));
        common.getPatientBasic("100060001", "INPATIENT_ADMISSION", null, null, "60001");
        Request request = yuTransport.last();
        assertThat(request.url()).startsWith("http://yu.internal/internal/v1/patients/100060001/basic?")
                .contains("purpose=INPATIENT_ADMISSION")
                .contains("registrationId=60001");
        assertThat(header(request, "X-Actor-User-Id")).isEqualTo("90001");
        assertThat(header(request, "X-Service-Token")).isEqualTo("yu-token");
    }

    @Test
    void liCallsCarryLiTokenNotYuToken() {
        li.listDrugs("阿莫西林");
        Request drugs = liTransport.last();
        assertThat(drugs.url()).startsWith("http://li.internal/internal/li/v1/drugs");
        assertThat(header(drugs, "X-Service-Token")).isEqualTo("li-catalog-token");
        assertThat(header(drugs, "Authorization")).isEqualTo("Bearer li-catalog-token");

        li.checkStock(new LiDrugPort.StockCheckRequest(List.of(
                new LiDrugPort.StockCheckItem("D1", new java.math.BigDecimal("2")))));
        Request stock = liTransport.last();
        assertThat(stock.httpMethod()).isEqualTo(Request.HttpMethod.POST);
        assertThat(stock.url()).isEqualTo("http://li.internal/internal/li/v1/drugs/stock-check");
        assertThat(header(stock, "X-Service-Token")).isEqualTo("li-catalog-token");
        assertThat(header(stock, "Authorization")).isEqualTo("Bearer li-catalog-token");
        assertThat(new String(stock.body(), StandardCharsets.UTF_8)).contains("\"drugId\":\"D1\"");
    }

    @Test
    void liBearerCredentialSelectedByInterfaceGroup() {
        // 目录（LI-CAT-01）用目录凭据
        li.listMedicalTechnologies(null, null, null, 1, 20);
        Request catalog = liTransport.last();
        assertThat(catalog.url()).startsWith("http://li.internal/internal/li/v1/medical-technologies");
        assertThat(header(catalog, "Authorization")).isEqualTo("Bearer li-catalog-token");
        assertThat(header(catalog, "X-Service-Token")).isEqualTo("li-catalog-token");

        // 检查推送/取消（LI-EXAM-01/05）用检查凭据
        li.pushExamExecution("idem-push-1", new com.carelink.inpatient.application.port.LiExamPort
                .ExamExecutionPushRequest("E1", "NO1", "61001", "2001", "3001", null, "PAID",
                        List.of()));
        Request push = liTransport.last();
        assertThat(push.url()).isEqualTo("http://li.internal/internal/li/v1/exam-executions");
        assertThat(header(push, "Authorization")).isEqualTo("Bearer li-exam-token");
        assertThat(header(push, "X-Service-Token")).isEqualTo("li-exam-token");
        assertThat(header(push, "Idempotency-Key")).isEqualTo("idem-push-1");

        li.cancelExamExecution("E1", "idem-cancel-1",
                new com.carelink.inpatient.application.port.LiExamPort
                        .ExamExecutionCancelRequest(List.of("R1"), "联调取消"));
        Request cancel = liTransport.last();
        assertThat(header(cancel, "Authorization")).isEqualTo("Bearer li-exam-token");
        assertThat(header(cancel, "X-Service-Token")).isEqualTo("li-exam-token");

        // 报告读取（LI-EXAM-02）用检查凭据
        li.listExamReports("61001", "grant-http");
        Request reports = liTransport.last();
        assertThat(reports.url()).startsWith("http://li.internal/internal/li/v1/exam-reports");
        assertThat(header(reports, "Authorization")).isEqualTo("Bearer li-exam-token");
        assertThat(header(reports, "X-Service-Token")).isEqualTo("li-exam-token");
        assertThat(header(reports, "X-CareLink-Grant")).isEqualTo("grant-http");
    }
}
