package com.carelink.inpatient.infrastructure.integration.joint;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Client;
import feign.Request;
import feign.RequestInterceptor;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.util.concurrent.TimeUnit;

/**
 * 余组认证客户端配置。只被 {@link YuAuthFeignClient} 的
 * {@code @FeignClient(configuration)} 引用，不要加 @Configuration。
 *
 * <p>与业务客户端不同：认证入口可能是余组公网地址，出站只透传追踪号，
 * 绝不附带 X-Service-Token / 内部服务 id / 密钥 / HMAC 签名，
 * 内部凭据不经公网外发；登录密码与用户 Bearer 由接口参数本身携带。</p>
 */
public class YuAuthFeignConfig {

    @Bean
    public RequestInterceptor yuAuthRequestInterceptor() {
        return template -> JointOutboundHeaders.apply(
                template::header, null, null, null,
                com.carelink.inpatient.infrastructure.security.TraceContext.currentTraceId());
    }

    @Bean
    public ErrorDecoder yuAuthErrorDecoder(ObjectMapper objectMapper) {
        return new JointFeignErrorDecoder(objectMapper);
    }

    @Bean
    public Request.Options yuAuthRequestOptions(
            @Value("${carelink.integration.feign.connect-timeout-ms:2000}") long connectTimeoutMs,
            @Value("${carelink.integration.feign.read-timeout-ms:10000}") long readTimeoutMs
    ) {
        return new Request.Options(
                Math.max(100, connectTimeoutMs), TimeUnit.MILLISECONDS,
                Math.max(100, readTimeoutMs), TimeUnit.MILLISECONDS,
                true);
    }

    /** 有限重试：仅幂等请求（auth/me 可重试，登录 POST 不重试）。 */
    @Bean
    public Retryer yuAuthRetryer(
            @Value("${carelink.integration.feign.max-attempts:3}") int maxAttempts,
            @Value("${carelink.integration.feign.retry-backoff-ms:200}") long backoffMs
    ) {
        return new JointFeignRetryer(maxAttempts, backoffMs);
    }

    @Bean
    public Client yuAuthBudgetedFeignClient(Environment environment) {
        return new BudgetedFeignClient(FeignCircuitBreaker.fromEnvironment(environment));
    }
}
