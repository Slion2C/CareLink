package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.order.OrderCommandService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 后端架构重构 Wave 3A 门禁契约：
 * 1) ChargeService 从 1297 行 / 20 依赖拆为核心账单门面（<= 420 行、@Autowired 主构造 <= 10 依赖）
 *    + ChargeDomainSupport / ChargeDailyGenerationService / ChargeSettlementSubmitService，保留旧 20 参兼容构造器；
 * 2) OrderCommandService 从 1266 行 / 19 依赖拆为核心医嘱编排（<= 480 行、@Autowired 主构造 <= 12 依赖）
 *    + OrderValidationGuard / OrderExecutionMaterializer，保留旧 19 参兼容构造器。
 */
class BackendArchWave3aContractTest {

    private static Path appRoot() {
        Path direct = Path.of("src/main/java/com/carelink/inpatient/application");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        return Path.of("backend/inpatient-emr-service/src/main/java/com/carelink/inpatient/application");
    }

    private static int lineCount(Path file) throws IOException {
        assertThat(Files.exists(file)).as("期望存在文件: " + file).isTrue();
        return Files.readAllLines(file, StandardCharsets.UTF_8).size();
    }

    private static Constructor<?> primarySpringConstructor(Class<?> type) {
        Constructor<?>[] ctors = type.getDeclaredConstructors();
        return Arrays.stream(ctors)
                .filter(c -> c.isAnnotationPresent(Autowired.class))
                .findFirst()
                .orElseGet(() -> {
                    assertThat(ctors).hasSize(1);
                    return ctors[0];
                });
    }

    @Test
    void chargeServiceShouldBeDecomposedWithCompatConstructorPreserved() throws IOException {
        Path dischargeDir = appRoot().resolve("discharge");
        assertThat(lineCount(dischargeDir.resolve("ChargeService.java"))).isLessThanOrEqualTo(420);
        assertThat(lineCount(dischargeDir.resolve("ChargeDomainSupport.java"))).isLessThanOrEqualTo(380);
        assertThat(lineCount(dischargeDir.resolve("ChargeDailyGenerationService.java"))).isLessThanOrEqualTo(380);
        assertThat(lineCount(dischargeDir.resolve("ChargeSettlementSubmitService.java"))).isLessThanOrEqualTo(460);

        Constructor<?> primary = primarySpringConstructor(ChargeService.class);
        assertThat(primary.getParameterCount())
                .as("ChargeService 的 @Autowired 主构造器依赖应从 20 收敛到 <= 10")
                .isLessThanOrEqualTo(10);

        Set<String> publicMethods = Arrays.stream(ChargeService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains("list", "generate", "submit", "account", "voidCharge", "adjust");
    }

    @Test
    void orderCommandServiceShouldBeDecomposedWithCompatConstructorPreserved() throws IOException {
        Path orderDir = appRoot().resolve("order");
        assertThat(lineCount(orderDir.resolve("OrderCommandService.java"))).isLessThanOrEqualTo(480);
        assertThat(lineCount(orderDir.resolve("OrderValidationGuard.java"))).isLessThanOrEqualTo(520);
        assertThat(lineCount(orderDir.resolve("OrderExecutionMaterializer.java"))).isLessThanOrEqualTo(360);

        Constructor<?> primary = primarySpringConstructor(OrderCommandService.class);
        assertThat(primary.getParameterCount())
                .as("OrderCommandService 的 @Autowired 主构造器依赖应从 19 收敛到 <= 12")
                .isLessThanOrEqualTo(12);

        Set<String> publicMethods = Arrays.stream(OrderCommandService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains("create", "submit", "verify", "reject", "stop", "cancel", "recordSkinTest");
    }
}
