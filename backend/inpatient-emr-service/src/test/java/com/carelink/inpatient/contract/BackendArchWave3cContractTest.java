package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.config.DemoFullScenarioSeeder;
import org.junit.jupiter.api.Test;

import java.io.IOException;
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
 * 后端架构重构 Wave 3C 门禁契约：
 * 将 2039 行的 DemoFullScenarioSeeder 按演示场景拆分为薄编排入口（<= 140 行）
 * + DemoSeedSqlSupport / DemoInpatientBaseSeeder / DemoOrderAndChargeSeeder / DemoEmrAndOutpatientSeeder，
 * 保持 @Transactional seedAll() 幂等语义与既有全部演示数据 100% 等价。
 */
class BackendArchWave3cContractTest {

    private static Path configDir() {
        Path direct = Path.of("src/main/java/com/carelink/inpatient/infrastructure/config");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        return Path.of("backend/inpatient-emr-service/src/main/java/com/carelink/inpatient/infrastructure/config");
    }

    private static int lineCount(Path file) throws IOException {
        assertThat(Files.exists(file)).as("期望存在文件: " + file).isTrue();
        return Files.readAllLines(file, StandardCharsets.UTF_8).size();
    }

    @Test
    void demoFullScenarioSeederShouldBeModularizedByScenario() throws IOException {
        Path dir = configDir();
        assertThat(lineCount(dir.resolve("DemoFullScenarioSeeder.java"))).isLessThanOrEqualTo(140);
        assertThat(lineCount(dir.resolve("DemoSeedSqlSupport.java"))).isLessThanOrEqualTo(320);
        assertThat(lineCount(dir.resolve("DemoInpatientBaseSeeder.java"))).isLessThanOrEqualTo(620);
        assertThat(lineCount(dir.resolve("DemoOrderAndChargeSeeder.java"))).isLessThanOrEqualTo(580);
        assertThat(lineCount(dir.resolve("DemoEmrAndOutpatientSeeder.java"))).isLessThanOrEqualTo(640);

        Set<String> publicMethods = Arrays.stream(DemoFullScenarioSeeder.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains("seedAll");
    }
}
