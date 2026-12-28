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
 * AI-002 结构化调用专用 Feign 配置：模型生成耗时远高于普通内部接口，不能共用
 * JointFeignConfig 的 10s 读超时（否则后端先掐断、前端 AI 超时形同虚设）。
 * 单次模型调用预算上限 60s，与前端 AI 同步接口 75s、助手总预算口径对齐；
 * 配置值超过上限时收敛到上限。只被 AiInternalFeignClient 引用，不要加
 * {@code @Configuration}，避免作用到全部客户端。
 */
public class JointAiFeignConfig {

    /** 单次模型调用预算上限（毫秒），与 JointAiAdapter/LocalOpenAiCompatibleAiPort 一致。 */
    static final long MAX_AI_CALL_TIMEOUT_MS = 60_000L;

    @Bean
    public RequestInterceptor jointAiRequestInterceptor(
            @Value("${carelink.integration.internal-service-id:}") String serviceId,
            @Value("${carelink.integration.internal-service-secret:}") String serviceSecret,
            @Value("${carelink.integration.yu-service-token:}") String yuServiceToken
    ) {
        return new JointRequestInterceptor(serviceId, serviceSecret, yuServiceToken);
    }

    @Bean
    public ErrorDecoder jointAiErrorDecoder(ObjectMapper objectMapper) {
        return new JointFeignErrorDecoder(objectMapper);
    }

    @Bean
    public Request.Options jointAiRequestOptions(
            @Value("${carelink.integration.ai.connect-timeout-ms:2000}") long connectTimeoutMs,
            @Value("${carelink.integration.ai.response-timeout-ms:60000}") long responseTimeoutMs
    ) {
        long readTimeoutMs = Math.min(
                Math.max(1000, responseTimeoutMs), MAX_AI_CALL_TIMEOUT_MS);
        return new Request.Options(
                Math.max(100, connectTimeoutMs), TimeUnit.MILLISECONDS,
                readTimeoutMs, TimeUnit.MILLISECONDS,
                true);
    }

    /** 结构化生成为非幂等 POST，不重试，避免重复生成与预算翻倍。 */
    @Bean
    public Retryer jointAiRetryer() {
        return new JointFeignRetryer(1, 0);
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
