package com.carelink.inpatient.infrastructure.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Redis 缓存/限流计数门面：所有 Redis 访问收口于此，统一降级语义。
 *
 * <ul>
 *   <li>未配置 Redis（无 StringRedisTemplate，如 test profile 排除自动配置）或
 *       carelink.cache.enabled=false：直接走 loader 直查，不报错。</li>
 *   <li>Redis 连接/命令失败：打一条 warn 日志并进入冷却期（failureCooldown），
 *       冷却期内跳过 Redis 直查，避免每请求都付连接超时；冷却后自动重试恢复。</li>
 *   <li>缓存值损坏（反序列化失败）：删键并直查回填，不把坏数据抛给业务。</li>
 *   <li>loader 抛出的业务异常原样上抛，绝不缓存异常/空值（防缓存穿透误伤与负缓存误判）。</li>
 * </ul>
 *
 * <p>键名：{carelink.redis-key-prefix}cache:{namespace}:{sha256(参数串)}，
 * 参数只进哈希不落明文（科室/护士查询参数不进 Redis 键空间明文）。
 * 失效：TTL 兜底 + 写操作按 namespace 前缀 SCAN 删除（不用 KEYS 阻塞 Redis）。
 */
public class CacheGateway {

    private static final Logger log = LoggerFactory.getLogger(CacheGateway.class);

    /** 固定窗口计数：INCR 与首次 PEXPIRE 原子执行，返回 {当前计数, 剩余毫秒}。 */
    private static final DefaultRedisScript<List> FIXED_WINDOW_SCRIPT = new DefaultRedisScript<>(
            "local c = redis.call('INCR', KEYS[1]) "
                    + "if c == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end "
                    + "return {c, redis.call('PTTL', KEYS[1])}",
            List.class);

    private final StringRedisTemplate redis; // 可为 null：未配置 Redis
    private final ObjectMapper objectMapper;
    private final CacheProperties properties;
    private final MeterRegistry meterRegistry; // 可为 null
    private final String keyPrefix;

    private volatile long unavailableUntilMs;

    public CacheGateway(StringRedisTemplate redis, ObjectMapper objectMapper,
                        CacheProperties properties, MeterRegistry meterRegistry, String keyPrefix) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.keyPrefix = (keyPrefix == null || keyPrefix.isBlank()) ? "ip:" : keyPrefix.trim();
    }

    /** 无 Redis 的禁用实例（手工构造服务/单测用），行为等同直查。 */
    public static CacheGateway disabled(ObjectMapper objectMapper) {
        CacheProperties properties = new CacheProperties();
        properties.setEnabled(false);
        return new CacheGateway(null, objectMapper, properties, null, "ip:");
    }

    public boolean redisConfigured() {
        return properties.isEnabled() && redis != null;
    }

    /** 当前是否处于 Redis 故障冷却（降级直查中）。 */
    public boolean degraded() {
        return redisConfigured() && System.currentTimeMillis() < unavailableUntilMs;
    }

    /**
     * Cache-aside 读取：命中返回缓存值，未命中/降级执行 loader 并回填（loader 返回 null 不缓存）。
     *
     * @param namespace 命名空间，如 dict:room-types、staff:nurse、rag:corpus-docs
     * @param params    区分键的参数串（进哈希，不落明文）
     */
    public <T> T getOrLoad(String namespace, String params, JavaType type, Duration ttl, Supplier<T> loader) {
        if (!redisConfigured() || degraded()) {
            return loader.get();
        }
        String key = key(namespace, params);
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                try {
                    T value = objectMapper.readValue(cached, type);
                    count("carelink.cache.requests", namespace, "hit");
                    return value;
                } catch (JsonProcessingException corrupt) {
                    log.warn("缓存值损坏，已删键直查 namespace={}", namespace);
                    redis.delete(key);
                }
            }
        } catch (RuntimeException ex) {
            onRedisFailure("get", namespace, ex);
            return loader.get();
        }
        count("carelink.cache.requests", namespace, "miss");
        T value = loader.get();
        if (value != null && ttl != null && !ttl.isZero() && !ttl.isNegative()) {
            try {
                redis.opsForValue().set(key, objectMapper.writeValueAsString(value), ttl);
            } catch (JsonProcessingException ex) {
                // 值不可序列化只影响缓存，不影响业务返回。
                log.warn("缓存回填序列化失败，跳过缓存 namespace={}: {}", namespace, ex.getMessage());
            } catch (RuntimeException ex) {
                onRedisFailure("set", namespace, ex);
            }
        }
        return value;
    }

    /** 按命名空间失效（写操作后调用）；降级/未配置时静默跳过，靠 TTL 兜底。 */
    public void evictNamespace(String namespace) {
        if (!redisConfigured() || degraded()) {
            return;
        }
        String pattern = keyPrefix + "cache:" + namespace + ":*";
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(pattern).count(200).build())) {
            while (cursor.hasNext()) {
                redis.delete(cursor.next());
            }
            count("carelink.cache.evictions", namespace, "ok");
        } catch (RuntimeException ex) {
            onRedisFailure("evict", namespace, ex);
        }
    }

    /** 固定窗口计数结果：count 为窗口内累计，retryAfterSeconds 为窗口剩余秒数（向上取整）。 */
    public record WindowCount(long count, long retryAfterSeconds) {
    }

    /**
     * 限流固定窗口计数（Redis Lua 原子 INCR+PEXPIRE）。
     * Redis 未配置/降级/失败时返回 empty，由调用方走本地计数兜底。
     */
    public Optional<WindowCount> incrementWindow(String namespace, String params, Duration window) {
        if (!redisConfigured() || degraded()) {
            return Optional.empty();
        }
        String key = keyPrefix + "ratelimit:" + namespace + ":" + sha256(params);
        try {
            List<?> result = redis.execute(FIXED_WINDOW_SCRIPT, List.of(key),
                    Long.toString(Math.max(1L, window.toMillis())));
            if (result == null || result.size() < 2) {
                return Optional.empty();
            }
            long count = ((Number) result.get(0)).longValue();
            long pttl = ((Number) result.get(1)).longValue();
            long retryAfter = pttl <= 0 ? window.toSeconds() : (pttl + 999) / 1000;
            return Optional.of(new WindowCount(count, Math.max(1L, retryAfter)));
        } catch (RuntimeException ex) {
            onRedisFailure("ratelimit", namespace, ex);
            return Optional.empty();
        }
    }

    private String key(String namespace, String params) {
        return keyPrefix + "cache:" + namespace + ":" + sha256(params == null ? "" : params);
    }

    private void onRedisFailure(String operation, String namespace, RuntimeException ex) {
        long cooldownMs = Math.max(0L, properties.getFailureCooldown().toMillis());
        unavailableUntilMs = System.currentTimeMillis() + cooldownMs;
        count("carelink.cache.errors", namespace, operation);
        // 冷却期内不再进 Redis，故本日志至多每冷却期一条，不刷屏。
        Throwable cause = ex.getCause() == null ? ex : ex.getCause();
        log.warn("Redis 不可用，缓存/限流降级直查（冷却 {}ms）operation={} namespace={}: {} ({})",
                cooldownMs, operation, namespace, ex.getMessage(), cause.toString());
    }

    private void count(String meter, String namespace, String result) {
        if (meterRegistry != null) {
            meterRegistry.counter(meter, "namespace", namespace, "result", result).increment();
        }
    }

    static String sha256(String raw) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
