package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Response;
import feign.codec.ErrorDecoder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class JointFeignErrorDecoder implements ErrorDecoder {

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
        return JointErrorBodies.toException(response.status(), body, objectMapper);
    }
}
