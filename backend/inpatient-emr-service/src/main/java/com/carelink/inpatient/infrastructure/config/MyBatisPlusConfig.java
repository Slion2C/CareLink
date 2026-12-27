package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.incrementer.IdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.mybatis.spring.annotation.MapperScan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.carelink.inpatient.infrastructure.persistence.mapper")
@EnableConfigurationProperties(SnowflakeProperties.class)
public class MyBatisPlusConfig {

    private static final Logger log = LoggerFactory.getLogger(MyBatisPlusConfig.class);

    /**
     * 显式配置节点标识时的 JVM 级单例：同 JVM 多 Spring Context 必须共享同一
     * Sequence，否则同 workerId 的两个生成器同毫秒会撞号（与默认单例同理）。
     */
    private static volatile DefaultIdentifierGenerator configuredGenerator;
    private static volatile long configuredWorkerId = -1;
    private static volatile long configuredDatacenterId = -1;

    /**
     * 统一主键生成器：所有 Spring Context 的 ASSIGN_ID Mapper 与静态 IdWorker.getId()
     * 必须共享同一 JVM 级 Sequence 单例，避免多上下文各自 new DefaultIdentifierGenerator()
     * 在同毫秒生成相同雪花 ID（同 host/PID 下 datacenterId/workerId 相同）。
     *
     * <p>P2：carelink.snowflake.worker-id/datacenter-id 显式配置时按配置建生成器
     * （多实例各配不同组合防跨实例撞号，只配一项另一项按 0）；未配置时沿用
     * MAC+PID 自动推导的默认单例，行为不变。
     */
    @Bean
    public IdentifierGenerator identifierGenerator(SnowflakeProperties snowflake) {
        DefaultIdentifierGenerator generator = createGenerator(snowflake);
        IdWorker.setIdentifierGenerator(generator);
        return generator;
    }

    /** 按配置创建/复用生成器单例（public 供配置单测直接验证节点位与校验）。 */
    public static DefaultIdentifierGenerator createGenerator(SnowflakeProperties snowflake) {
        if (snowflake == null || !snowflake.isConfigured()) {
            return DefaultIdentifierGenerator.getInstance();
        }
        snowflake.validate();
        long workerId = snowflake.getWorkerId() == null ? 0 : snowflake.getWorkerId();
        long datacenterId = snowflake.getDatacenterId() == null ? 0 : snowflake.getDatacenterId();
        synchronized (MyBatisPlusConfig.class) {
            if (configuredGenerator == null) {
                configuredGenerator = new DefaultIdentifierGenerator(workerId, datacenterId);
                configuredWorkerId = workerId;
                configuredDatacenterId = datacenterId;
                log.info("雪花 ID 使用显式节点标识 workerId={} datacenterId={}", workerId, datacenterId);
            } else if (configuredWorkerId != workerId || configuredDatacenterId != datacenterId) {
                // 同 JVM 后建的 Context 配了不同节点标识：为防同毫秒撞号仍复用先建单例，
                // 多实例区分应靠不同进程的环境变量，而不是同进程多 Context。
                log.warn("雪花节点标识与已建单例不一致（已建 workerId={} datacenterId={}，本次 workerId={} datacenterId={}），复用已建单例防撞号",
                        configuredWorkerId, configuredDatacenterId, workerId, datacenterId);
            }
            return configuredGenerator;
        }
    }

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(100L);
        interceptor.addInnerInterceptor(pagination);
        return interceptor;
    }
}
