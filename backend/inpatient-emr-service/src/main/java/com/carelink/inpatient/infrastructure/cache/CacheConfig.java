package com.carelink.inpatient.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 缓存装配：StringRedisTemplate / MeterRegistry 均以 ObjectProvider 可选注入，
 * 无 Redis（test profile 排除自动配置、本地未起 Redis）时应用照常启动并降级直查。
 */
@Configuration
@EnableConfigurationProperties({CacheProperties.class, RateLimitProperties.class})
public class CacheConfig {

    @Bean
    public CacheGateway cacheGateway(ObjectProvider<StringRedisTemplate> redisProvider,
                                     ObjectMapper objectMapper,
                                     CacheProperties properties,
                                     ObjectProvider<MeterRegistry> meterRegistryProvider,
                                     @Value("${carelink.redis-key-prefix:ip:}") String keyPrefix) {
        return new CacheGateway(redisProvider.getIfAvailable(), objectMapper, properties,
                meterRegistryProvider.getIfAvailable(), keyPrefix);
    }

    /**
     * 缓存健康指示器：Redis 故障只报 degraded 明细、状态恒 UP——缓存是可降级依赖，
     * 不能因 Redis 停机把 /actuator/health 打成 DOWN 触发容器误杀/摘流。
     * （Spring 自带 redis 健康指示器已在 application.yml 关闭，由本指示器替代。）
     */
    @Bean("carelinkCacheHealthIndicator")
    public HealthIndicator carelinkCacheHealthIndicator(CacheGateway cacheGateway) {
        return () -> Health.up()
                .withDetail("redisConfigured", cacheGateway.redisConfigured())
                .withDetail("status", !cacheGateway.redisConfigured() ? "disabled"
                        : cacheGateway.degraded() ? "degraded-direct-query" : "ok")
                .build();
    }
}
