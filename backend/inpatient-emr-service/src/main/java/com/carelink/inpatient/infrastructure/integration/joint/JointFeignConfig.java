package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Request;
import feign.RequestInterceptor;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.TimeUnit;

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

    /** 显式连接/读取超时，避免上游挂起拖住住院域线程（可经配置调整）。 */
    @Bean
    public Request.Options jointRequestOptions(
            @Value("${carelink.integration.feign.connect-timeout-ms:2000}") long connectTimeoutMs,
            @Value("${carelink.integration.feign.read-timeout-ms:10000}") long readTimeoutMs
    ) {
        return new Request.Options(
                Math.max(100, connectTimeoutMs), TimeUnit.MILLISECONDS,
                Math.max(100, readTimeoutMs), TimeUnit.MILLISECONDS,
                true);
    }

    /** 有限重试：仅幂等请求，默认最多 3 次尝试（含首次）。 */
    @Bean
    public Retryer jointRetryer(
            @Value("${carelink.integration.feign.max-attempts:3}") int maxAttempts,
            @Value("${carelink.integration.feign.retry-backoff-ms:200}") long backoffMs
    ) {
        return new JointFeignRetryer(maxAttempts, backoffMs);
    }
}
