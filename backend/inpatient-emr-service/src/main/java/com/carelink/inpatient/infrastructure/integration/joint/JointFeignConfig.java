package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.RequestInterceptor;
import feign.codec.ErrorDecoder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

/**
 * 只被 @FeignClient(configuration) 引用。不要加 @Configuration，避免被组件扫描后作用到全部客户端两次。
 */
public class JointFeignConfig {

    @Bean
    public RequestInterceptor jointRequestInterceptor(
            @Value("${carelink.integration.internal-service-id:}") String serviceId,
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret
    ) {
        return new JointRequestInterceptor(serviceId, serviceSecret);
    }

    @Bean
    public ErrorDecoder jointErrorDecoder(ObjectMapper objectMapper) {
        return new JointFeignErrorDecoder(objectMapper);
    }
}
