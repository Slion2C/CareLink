package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointErrorBodies;
import com.carelink.inpatient.infrastructure.integration.joint.JointFeignErrorDecoder;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class JointFeignErrorDecoderTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JointFeignErrorDecoder decoder = new JointFeignErrorDecoder(objectMapper);

    @Test
    void readsEnvelopeMessageInsteadOfRawJson() {
        Exception denied = decoder.decode("Common#get", response(403,
                "{\"code\":50003,\"message\":\"越权访问患者\",\"traceId\":\"tr-1\"}"));
        assertThat(denied).isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class);
        assertThat(denied).hasMessage("越权访问患者");

        Exception conflict = decoder.decode("Pay#create", response(409,
                "{\"code\":50008,\"message\":\"幂等冲突\",\"traceId\":\"tr-2\"}"));
        assertThat(conflict).isInstanceOf(DomainExceptions.IdempotencyConflictException.class);
        assertThat(conflict).hasMessage("幂等冲突");

        Exception missingDoctor = decoder.decode("Common#doctorByUser", response(404,
                "{\"code\":50004,\"message\":\"无对应医生档案\",\"traceId\":\"tr-3\"}"));
        assertThat(missingDoctor).isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThat(missingDoctor).hasMessage("无对应医生档案");
    }

    @Test
    void emptyOrNonJsonBodyFallsBackToHttpStatus() {
        Exception empty = decoder.decode("Ai#stream", response(500, ""));
        assertThat(empty).isInstanceOf(DomainExceptions.ExternalServiceException.class);

        Exception text = JointErrorBodies.toException(404, "doctor missing", objectMapper);
        assertThat(text).isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThat(text).hasMessage("外部资源不存在"); // 非 JSON 上游体不透传原文
    }

    @Test
    void unauthorizedMapsToServiceAuthNotExternalDependency() {
        Exception auth = decoder.decode("Common#get", response(401, "<html>gateway auth failed</html>"));
        assertThat(auth).isInstanceOf(DomainExceptions.ServiceAuthException.class);
        assertThat(auth.getMessage()).doesNotContain("gateway");
    }

    private static Response response(int status, String body) {
        Request request = Request.create(
                Request.HttpMethod.GET,
                "http://common.internal/internal/v1/doctors/by-user/U1",
                Map.of(),
                null,
                StandardCharsets.UTF_8,
                null
        );
        Response.Builder builder = Response.builder().status(status).reason("error").request(request);
        if (body != null && !body.isEmpty()) {
            builder.body(body, StandardCharsets.UTF_8);
        }
        return builder.build();
    }
}
