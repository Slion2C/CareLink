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
 * 李组专用 Feign 配置，只被 LiInternalFeignClient 引用。不要加 @Configuration。
 */
public class LiJointFeignConfig {

    @Bean
    public RequestInterceptor liRequestInterceptor(
            @Value("${carelink.integration.internal-service-id:}") String serviceId,
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret,
            @Value("${carelink.integration.li-service-token:}") String liServiceToken,
            @Value("${carelink.integration.li-exam-token:}") String liExamToken
    ) {
        // 本配置仅供李组客户端：目录/药品用 liServiceToken、检查推送/取消/报告
        // 用 liExamToken，均以 Authorization: Bearer 发送并保留 X-Service-Token
        // 同值兼容；绝不转发余组令牌与用户 Bearer。
        return new JointRequestInterceptor(serviceId, serviceSecret, liServiceToken, liExamToken);
    }

    @Bean
    public ErrorDecoder liErrorDecoder(ObjectMapper objectMapper) {
        return new JointFeignErrorDecoder(objectMapper);
    }

    /** 显式连接/读取超时，避免上游挂起拖住住院域线程（可经配置调整）。 */
    @Bean
    public Request.Options liRequestOptions(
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
    public Retryer liRetryer(
            @Value("${carelink.integration.feign.max-attempts:3}") int maxAttempts,
            @Value("${carelink.integration.feign.retry-backoff-ms:200}") long backoffMs
    ) {
        return new JointFeignRetryer(maxAttempts, backoffMs);
    }

    /**
     * 出站收敛客户端：熔断（每 Feign 客户端子上下文一份，实例互不共享）
     * + 单请求总预算（串行调用共享截止时间）。
     */
    @Bean
    public Client budgetedFeignClient(Environment environment) {
        return new BudgetedFeignClient(FeignCircuitBreaker.fromEnvironment(environment));
    }
}
