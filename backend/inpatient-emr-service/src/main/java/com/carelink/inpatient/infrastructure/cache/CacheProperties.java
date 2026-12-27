package com.carelink.inpatient.infrastructure.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Redis 缓存开关与 TTL（carelink.cache.*）。
 *
 * <p>缓存只承载可重建的参考数据（字典/病区/科室与护士展示名/RAG 知识语料）与限流计数，
 * 不承载病历、患者数据或鉴权结论。enabled=false 或 Redis 不可达时一律降级直查，
 * 不影响业务正确性（见 {@link CacheGateway}）。本地演示无 Redis 时可直接关闭。
 */
@ConfigurationProperties(prefix = "carelink.cache")
public class CacheProperties {

    /** 总开关：false 时完全不连 Redis，全部直查/本地限流。 */
    private boolean enabled = true;
    /** 字典/病区/RAG 配置列表 TTL；写操作另有写时失效，TTL 只是兜底。 */
    private Duration dictionaryTtl = Duration.ofMinutes(5);
    /** 科室/护士展示名 TTL（跨组主数据，沈组无写入口，只能靠 TTL 收敛）。 */
    private Duration staffTtl = Duration.ofSeconds(60);
    /** RAG 知识语料（文档/技能）TTL；RAG 配置写操作写时失效。 */
    private Duration ragTtl = Duration.ofMinutes(5);
    /** Redis 故障后跳过 Redis 的冷却时长，避免每请求都付连接超时。 */
    private Duration failureCooldown = Duration.ofSeconds(15);

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getDictionaryTtl() {
        return dictionaryTtl;
    }

    public void setDictionaryTtl(Duration dictionaryTtl) {
        this.dictionaryTtl = dictionaryTtl;
    }

    public Duration getStaffTtl() {
        return staffTtl;
    }

    public void setStaffTtl(Duration staffTtl) {
        this.staffTtl = staffTtl;
    }

    public Duration getRagTtl() {
        return ragTtl;
    }

    public void setRagTtl(Duration ragTtl) {
        this.ragTtl = ragTtl;
    }

    public Duration getFailureCooldown() {
        return failureCooldown;
    }

    public void setFailureCooldown(Duration failureCooldown) {
        this.failureCooldown = failureCooldown;
    }
}
