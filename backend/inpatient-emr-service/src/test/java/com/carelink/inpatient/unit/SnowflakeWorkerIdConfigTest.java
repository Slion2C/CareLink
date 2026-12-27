package com.carelink.inpatient.unit;

import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.carelink.inpatient.infrastructure.config.MyBatisPlusConfig;
import com.carelink.inpatient.infrastructure.config.SnowflakeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P2 雪花 workerId/datacenterId 可配置：未配置沿用自动推导单例；
 * 显式配置生成 ID 的节点位与配置一致；越界拒绝；空字符串绑定为未配置。
 *
 * <p>注意 createGenerator 的显式单例是 JVM 级的，本测试固定用 (3,1)，
 * 后续同 JVM 上下文若配不同组合会复用该单例（生产靠不同进程环境变量区分）。
 */
class SnowflakeWorkerIdConfigTest {

    @Test
    void unconfiguredUsesAutoDerivedSingleton() {
        SnowflakeProperties properties = new SnowflakeProperties();
        assertThat(properties.isConfigured()).isFalse();
        assertThat(MyBatisPlusConfig.createGenerator(properties))
                .isSameAs(DefaultIdentifierGenerator.getInstance());
        assertThat(MyBatisPlusConfig.createGenerator(null))
                .isSameAs(DefaultIdentifierGenerator.getInstance());
    }

    @Test
    void configuredIdsAreEmbeddedInGeneratedId() {
        SnowflakeProperties properties = new SnowflakeProperties();
        properties.setWorkerId(3L);
        properties.setDatacenterId(1L);

        DefaultIdentifierGenerator generator = MyBatisPlusConfig.createGenerator(properties);
        long id = generator.nextId(new Object()).longValue();
        // Sequence 位布局：datacenterId << 17 | workerId << 12 | sequence(12 bit)
        assertThat((id >> 12) & 0x1F).isEqualTo(3L);
        assertThat((id >> 17) & 0x1F).isEqualTo(1L);
        // 同 JVM 重复创建复用同一单例，防同毫秒撞号。
        assertThat(MyBatisPlusConfig.createGenerator(properties)).isSameAs(generator);
    }

    @Test
    void outOfRangeIdsAreRejected() {
        SnowflakeProperties worker = new SnowflakeProperties();
        worker.setWorkerId(32L);
        assertThatThrownBy(() -> MyBatisPlusConfig.createGenerator(worker))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("carelink.snowflake.worker-id");

        SnowflakeProperties datacenter = new SnowflakeProperties();
        datacenter.setDatacenterId(-1L);
        assertThatThrownBy(() -> MyBatisPlusConfig.createGenerator(datacenter))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("carelink.snowflake.datacenter-id");
    }

    @Test
    void binderReadsEnvStyleKeysAndEmptyMeansUnconfigured() {
        MapConfigurationPropertySource source = new MapConfigurationPropertySource(Map.of(
                "carelink.snowflake.worker-id", "5",
                "carelink.snowflake.datacenter-id", "2"));
        SnowflakeProperties bound = new Binder(source)
                .bind("carelink.snowflake", SnowflakeProperties.class).get();
        assertThat(bound.getWorkerId()).isEqualTo(5L);
        assertThat(bound.getDatacenterId()).isEqualTo(2L);

        // application.yml 中 ${CARELINK_SNOWFLAKE_WORKER_ID:} 未注入时为空字符串，
        // 必须绑定为 null（未配置），不能让默认启动失败。
        MapConfigurationPropertySource empty = new MapConfigurationPropertySource(Map.of(
                "carelink.snowflake.worker-id", "",
                "carelink.snowflake.datacenter-id", ""));
        // 全部为空时 Binder 无值可绑（Boot 装配时用默认构造的 Bean，字段保持 null）；
        // 若空字符串转换失败这里会抛 BindException，而不是返回空结果。
        SnowflakeProperties unbound = new Binder(empty)
                .bind("carelink.snowflake", SnowflakeProperties.class)
                .orElseGet(SnowflakeProperties::new);
        assertThat(unbound.isConfigured()).isFalse();
    }
}
