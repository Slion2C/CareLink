package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Response;
import feign.RetryableException;
import feign.codec.ErrorDecoder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

public class JointFeignErrorDecoder implements ErrorDecoder {

    /** 网关/上游暂时不可用：仅幂等请求交给 Retryer 有限重试，其余直接映射。 */
    private static final Set<Integer> RETRYABLE_STATUSES = Set.of(502, 503, 504);

    private final ObjectMapper objectMapper;

    public JointFeignErrorDecoder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public Exception decode(String methodKey, Response response) {
        String body = "";
        if (response.body() != null) {
            try (var input = response.body().asInputStream()) {
                body = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException ex) {
                body = "";
            }
        }
        if (RETRYABLE_STATUSES.contains(response.status())
                && JointFeignRetryer.isIdempotent(response.request())) {
            return new RetryableException(
                    response.status(),
                    "外部服务暂时不可用 HTTP " + response.status(),
                    response.request().httpMethod(),
                    (Throwable) null,
                    (Long) null,
                    response.request());
        }
        return JointErrorBodies.toException(response.status(), body, objectMapper);
    }
}
