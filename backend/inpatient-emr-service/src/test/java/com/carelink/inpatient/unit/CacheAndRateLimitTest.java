package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.cache.CacheGateway;
import com.carelink.inpatient.infrastructure.cache.CacheProperties;
import com.carelink.inpatient.infrastructure.cache.RateLimitFilter;
import com.carelink.inpatient.infrastructure.cache.RateLimitProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Redis 缓存/限流降级语义：无 Redis、连接失败、缓存损坏都必须直查不崩；
 * 限流本地兜底超限返回 429 中文提示，健康检查豁免。
 */
class CacheAndRateLimitTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JavaType stringListType =
            objectMapper.getTypeFactory().constructType(new TypeReference<List<String>>() { });

    @Test
    @DisplayName("无 Redis 时缓存直查 loader，不报错")
    void disabledGatewayLoadsDirectly() {
        CacheGateway gateway = CacheGateway.disabled(objectMapper);
        AtomicInteger loads = new AtomicInteger();
        List<String> value = gateway.getOrLoad("dict:test", "", stringListType, Duration.ofMinutes(5),
                () -> {
                    loads.incrementAndGet();
                    return List.of("心内科");
                });
        assertThat(value).containsExactly("心内科");
        assertThat(loads.get()).isEqualTo(1);
        assertThat(gateway.redisConfigured()).isFalse();
        assertThat(gateway.incrementWindow("ip", "127.0.0.1", Duration.ofMinutes(1))).isEmpty();
    }

    @Test
    @DisplayName("Redis 连接失败降级直查并进入冷却，冷却期内不再打 Redis")
    void redisFailureDegradesWithCooldown() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenThrow(new RuntimeException("Connection refused"));
        CacheGateway gateway = new CacheGateway(redis, objectMapper, new CacheProperties(), null, "ip:");

        AtomicInteger loads = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            List<String> value = gateway.getOrLoad("dict:test", "", stringListType, Duration.ofMinutes(5),
                    () -> {
                        loads.incrementAndGet();
                        return List.of("呼吸内科");
                    });
            assertThat(value).containsExactly("呼吸内科");
        }
        assertThat(loads.get()).isEqualTo(3);
        assertThat(gateway.degraded()).isTrue();
        // 冷却期内只尝试过一次 Redis，后续直接直查
        verify(ops, times(1)).get(anyString());
        // 限流计数同样降级为空，由本地计数兜底
        assertThat(gateway.incrementWindow("ip", "127.0.0.1", Duration.ofMinutes(1))).isEmpty();
    }

    @Test
    @DisplayName("缓存命中不执行 loader；缓存损坏删键直查")
    void cacheHitAndCorruptValue() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        CacheGateway gateway = new CacheGateway(redis, objectMapper, new CacheProperties(), null, "ip:");

        when(ops.get(anyString())).thenReturn("[\"心内科\",\"呼吸内科\"]");
        AtomicInteger loads = new AtomicInteger();
        List<String> hit = gateway.getOrLoad("dict:test", "", stringListType, Duration.ofMinutes(5),
                () -> {
                    loads.incrementAndGet();
                    return List.of("不应执行");
                });
        assertThat(hit).containsExactly("心内科", "呼吸内科");
        assertThat(loads.get()).isZero();

        when(ops.get(anyString())).thenReturn("{损坏的JSON");
        List<String> reloaded = gateway.getOrLoad("dict:test", "", stringListType, Duration.ofMinutes(5),
                () -> List.of("药房"));
        assertThat(reloaded).containsExactly("药房");
        verify(redis).delete(anyString());
    }

    @Test
    @DisplayName("写时失效按命名空间 SCAN 删除；Redis 故障时静默跳过")
    void evictNamespaceScansAndDegrades() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        Cursor<String> cursor = mock(Cursor.class);
        when(cursor.hasNext()).thenReturn(true, true, false);
        when(cursor.next()).thenReturn("ip:cache:dict:wards:aaa", "ip:cache:dict:wards:bbb");
        when(redis.scan(any(ScanOptions.class))).thenReturn(cursor);
        CacheGateway gateway = new CacheGateway(redis, objectMapper, new CacheProperties(), null, "ip:");
        gateway.evictNamespace("dict:wards");
        verify(redis).delete("ip:cache:dict:wards:aaa");
        verify(redis).delete("ip:cache:dict:wards:bbb");

        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        when(broken.scan(any(ScanOptions.class))).thenThrow(new RuntimeException("Connection refused"));
        CacheGateway degraded = new CacheGateway(broken, objectMapper, new CacheProperties(), null, "ip:");
        degraded.evictNamespace("dict:wards"); // 不抛异常
        assertThat(degraded.degraded()).isTrue();
    }

    @Test
    @DisplayName("Redis 固定窗口计数解析 count 与 Retry-After")
    void redisWindowCountParsed() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any()))
                .thenReturn(List.of(7L, 42_500L));
        CacheGateway gateway = new CacheGateway(redis, objectMapper, new CacheProperties(), null, "ip:");
        Optional<CacheGateway.WindowCount> count =
                gateway.incrementWindow("actor", "u-1", Duration.ofMinutes(1));
        assertThat(count).isPresent();
        assertThat(count.get().count()).isEqualTo(7L);
        assertThat(count.get().retryAfterSeconds()).isEqualTo(43L);
    }

    @Test
    @DisplayName("限流本地兜底：超限 429 中文提示 + Retry-After，健康检查豁免")
    void rateLimitLocalFallbackAndHealthExempt() throws Exception {
        // 纯单测自建 properties（不读 test profile 的 rate-limit.enabled=false），显式开启。
        RateLimitProperties properties = new RateLimitProperties();
        properties.setEnabled(true);
        properties.setIpLimit(2);
        properties.setActorLimit(0);
        RateLimitFilter filter = new RateLimitFilter(
                CacheGateway.disabled(objectMapper), properties, objectMapper, null);
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (req, resp) -> passed.incrementAndGet();

        for (int i = 0; i < 2; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request("/api/inpatient/v1/wards"), response, chain);
            assertThat(response.getStatus()).isEqualTo(200);
        }
        MockHttpServletResponse limited = new MockHttpServletResponse();
        filter.doFilter(request("/api/inpatient/v1/wards"), limited, chain);
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isNotBlank();
        assertThat(limited.getContentAsString()).contains("请求过于频繁，请稍后再试");
        assertThat(limited.getContentAsString()).contains("\"code\":429");
        assertThat(passed.get()).isEqualTo(2);

        // 健康检查与 actuator 不限流
        for (int i = 0; i < 5; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request("/api/inpatient/v1/health"), response, chain);
            assertThat(response.getStatus()).isEqualTo(200);
            MockHttpServletResponse actuator = new MockHttpServletResponse();
            filter.doFilter(request("/actuator/health"), actuator, chain);
            assertThat(actuator.getStatus()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("演示登录令牌签发按 IP 收紧限流")
    void authTokenTierIsStricter() throws Exception {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setEnabled(true);
        properties.setIpLimit(1000);
        properties.setAuthTokenIpLimit(1);
        RateLimitFilter filter = new RateLimitFilter(
                CacheGateway.disabled(objectMapper), properties, objectMapper, null);
        FilterChain chain = (req, resp) -> { };

        MockHttpServletResponse first = new MockHttpServletResponse();
        filter.doFilter(request("/api/inpatient/v1/demo-auth/token"), first, chain);
        assertThat(first.getStatus()).isEqualTo(200);
        MockHttpServletResponse second = new MockHttpServletResponse();
        filter.doFilter(request("/api/inpatient/v1/demo-auth/token"), second, chain);
        assertThat(second.getStatus()).isEqualTo(429);
    }

    private MockHttpServletRequest request(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRemoteAddr("127.0.0.1");
        return request;
    }
}
