package com.hospital.registration;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

/**
 * CareLink 挂号微服务启动类（预约挂号功能）
 */
@SpringBootApplication
@MapperScan("com.hospital.registration.mapper")
@EnableFeignClients(basePackages = "com.hospital.registration")
public class
RegistrationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(RegistrationServiceApplication.class, args);
    }
}
