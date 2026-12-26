package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.ai.AiToolService;
import com.carelink.inpatient.application.bed.BedAllocationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 后端架构重构 Wave 2A 门禁契约：
 * 1) AiToolService 从 1948 行 / 27 依赖拆为薄调度器（<= 450 行、Spring 构造参数 <= 10）+ 3 个内聚协作者；
 * 2) BedAllocationService 从 1784 行拆为核心占床/释放服务（<= 750 行）+ 查询推荐服务 + 临时加床服务，
 *    同时保持既有对外 public 方法与兼容构造器 100% 不变。
 */
class BackendArchWave2aContractTest {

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
    void aiToolServiceShouldBeDecomposedIntoThinOrchestratorAndCohesiveHandlers() throws IOException {
        Path aiDir = appRoot().resolve("ai");
        assertThat(lineCount(aiDir.resolve("AiToolService.java"))).isLessThanOrEqualTo(450);
        assertThat(lineCount(aiDir.resolve("AiToolAuditSupport.java"))).isLessThanOrEqualTo(550);
        assertThat(lineCount(aiDir.resolve("AiClinicalContextToolHandler.java"))).isLessThanOrEqualTo(680);
        assertThat(lineCount(aiDir.resolve("AiEmrHistoryToolHandler.java"))).isLessThanOrEqualTo(780);

        Constructor<?> primary = primarySpringConstructor(AiToolService.class);
        assertThat(primary.getParameterCount())
                .as("AiToolService 主构造器依赖应从 27 收敛到 <= 10")
                .isLessThanOrEqualTo(10);

        Set<String> publicMethods = Arrays.stream(AiToolService.class.getDeclaredMethods())
                .filter(m -> java.lang.reflect.Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains("assertEmrGenerationAllowed", "list", "execute");
    }

    @Test
    void bedAllocationServiceShouldBeDecomposedWhilePreservingPublicApiAndCompatConstructor() throws IOException {
        Path bedDir = appRoot().resolve("bed");
        assertThat(lineCount(bedDir.resolve("BedAllocationService.java"))).isLessThanOrEqualTo(750);
        assertThat(lineCount(bedDir.resolve("BedRecommendationQueryService.java"))).isLessThanOrEqualTo(720);
        assertThat(lineCount(bedDir.resolve("TemporaryBedService.java"))).isLessThanOrEqualTo(420);

        Constructor<?> primary = primarySpringConstructor(BedAllocationService.class);
        assertThat(primary.getParameterCount())
                .as("BedAllocationService 的 @Autowired 主构造器依赖应收敛到 <= 12")
                .isLessThanOrEqualTo(12);

        Set<String> publicMethods = Arrays.stream(BedAllocationService.class.getDeclaredMethods())
                .filter(m -> java.lang.reflect.Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains(
                "availability",
                "recommend",
                "recommendForApplication",
                "temporaryBedOptions",
                "assign",
                "release",
                "createTemporaryBed",
                "reserveForApplication",
                "releaseForCancelledEncounter"
        );
    }
}
