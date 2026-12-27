package com.carelink.inpatient.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 雪花 ID 节点标识（carelink.snowflake.*，P2 多实例部署可区分）。
 *
 * <p>默认不配置（null）：沿用 MyBatis-Plus DefaultIdentifierGenerator 按
 * MAC+PID 自动推导 workerId/datacenterId 的现状，单实例行为不变。
 * 多实例部署时为每个实例显式注入互不相同的组合，例如环境变量
 * CARELINK_SNOWFLAKE_WORKER_ID=1、CARELINK_SNOWFLAKE_DATACENTER_ID=0，
 * 避免同毫秒跨实例生成相同主键。取值范围 0～31（各 5 bit）；
 * 只配一项时另一项按 0 处理。
 */
@ConfigurationProperties(prefix = "carelink.snowflake")
public class SnowflakeProperties {

    /** 工作节点 ID（0～31），null 表示自动推导。 */
    private Long workerId;

    /** 数据中心 ID（0～31），null 表示自动推导。 */
    private Long datacenterId;

    public Long getWorkerId() {
        return workerId;
    }

    public void setWorkerId(Long workerId) {
        this.workerId = workerId;
    }

    public Long getDatacenterId() {
        return datacenterId;
    }

    public void setDatacenterId(Long datacenterId) {
        this.datacenterId = datacenterId;
    }

    /** 是否显式配置了节点标识（任一项非 null 即视为显式配置）。 */
    public boolean isConfigured() {
        return workerId != null || datacenterId != null;
    }

    /** 校验显式配置的取值范围，越界直接拒绝启动，避免静默截断导致节点撞号。 */
    public void validate() {
        requireInRange("carelink.snowflake.worker-id", workerId);
        requireInRange("carelink.snowflake.datacenter-id", datacenterId);
    }

    private static void requireInRange(String name, Long value) {
        if (value != null && (value < 0 || value > 31)) {
            throw new IllegalStateException(name + " 必须在 0～31 之间，当前为 " + value);
        }
    }
}
