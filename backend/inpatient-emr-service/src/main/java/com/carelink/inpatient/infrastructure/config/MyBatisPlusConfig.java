package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.incrementer.IdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.carelink.inpatient.infrastructure.persistence.mapper")
public class MyBatisPlusConfig {

    /**
     * 统一主键生成器：所有 Spring Context 的 ASSIGN_ID Mapper 与静态 IdWorker.getId()
     * 必须共享同一 JVM 级 Sequence 单例，避免多上下文各自 new DefaultIdentifierGenerator()
     * 在同毫秒生成相同雪花 ID（同 host/PID 下 datacenterId/workerId 相同）。
     */
    @Bean
    public IdentifierGenerator identifierGenerator() {
        DefaultIdentifierGenerator generator = DefaultIdentifierGenerator.getInstance();
        IdWorker.setIdentifierGenerator(generator);
        return generator;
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
