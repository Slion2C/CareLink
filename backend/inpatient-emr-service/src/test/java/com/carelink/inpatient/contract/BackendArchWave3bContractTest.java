package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.ai.AiGenerationService;
import com.carelink.inpatient.application.encounter.EncounterCommandService;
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
 * 后端架构重构 Wave 3B 门禁契约：
 * 1) EncounterCommandService 从 1303 行 / 18 依赖拆为核心入科/转科编排（<= 560 行、@Autowired 主构造 <= 12 依赖）
 *    + EncounterPlacementGuard / EncounterReissueService，并将原始 SQL 下沉至 infrastructure/persistence/EncounterBlockingReferenceRepository；
 * 2) AiGenerationService 从 1610 行 / 18 依赖拆为核心生成调度（<= 580 行、主构造 <= 12 依赖）
 *    + AiGenerationSectionBuilder / AiConsultationGenerationService，保持严格单向依赖 DAG 与既有公开方法。
 */
class BackendArchWave3bContractTest {

    private static Path mainRoot() {
        Path direct = Path.of("src/main/java/com/carelink/inpatient");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        return Path.of("backend/inpatient-emr-service/src/main/java/com/carelink/inpatient");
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
    void encounterCommandServiceShouldBeDecomposedAndJdbcQueryMovedToPersistenceLayer() throws IOException {
        Path encDir = mainRoot().resolve("application/encounter");
        Path repoFile = mainRoot().resolve("infrastructure/persistence/EncounterBlockingReferenceRepository.java");

        assertThat(lineCount(repoFile)).isLessThanOrEqualTo(100);
        assertThat(lineCount(encDir.resolve("EncounterCommandService.java"))).isLessThanOrEqualTo(560);
        assertThat(lineCount(encDir.resolve("EncounterPlacementGuard.java"))).isLessThanOrEqualTo(520);
        assertThat(lineCount(encDir.resolve("EncounterReissueService.java"))).isLessThanOrEqualTo(320);

        String encSource = Files.readString(encDir.resolve("EncounterCommandService.java"), StandardCharsets.UTF_8);
        String reissueSource = Files.readString(encDir.resolve("EncounterReissueService.java"), StandardCharsets.UTF_8);
        assertThat(encSource).as("EncounterCommandService 不应再直接执行 jdbcTemplate SQL 查询").doesNotContain("jdbcTemplate.query");
        assertThat(reissueSource).as("EncounterReissueService 应通过仓储查询阻塞引用，不直接使用 JdbcTemplate").doesNotContain("JdbcTemplate");

        Constructor<?> primary = primarySpringConstructor(EncounterCommandService.class);
        assertThat(primary.getParameterCount())
                .as("EncounterCommandService 的 @Autowired 主构造器依赖应从 18 收敛到 <= 12")
                .isLessThanOrEqualTo(12);

        Set<String> publicMethods = Arrays.stream(EncounterCommandService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains("admit", "transfer", "reissue");
    }

    @Test
    void aiGenerationServiceShouldBeDecomposedIntoAcyclicCollaborators() throws IOException {
        Path aiDir = mainRoot().resolve("application/ai");
        assertThat(lineCount(aiDir.resolve("AiGenerationService.java"))).isLessThanOrEqualTo(580);
        assertThat(lineCount(aiDir.resolve("AiGenerationSectionBuilder.java"))).isLessThanOrEqualTo(520);
        assertThat(lineCount(aiDir.resolve("AiConsultationGenerationService.java"))).isLessThanOrEqualTo(620);

        Constructor<?> primary = primarySpringConstructor(AiGenerationService.class);
        assertThat(primary.getParameterCount())
                .as("AiGenerationService 主构造器依赖应从 18 收敛到 <= 12")
                .isLessThanOrEqualTo(12);

        Set<String> publicMethods = Arrays.stream(AiGenerationService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains("start", "startFromConsultation", "get", "cancel", "resolveSectionTitle");
    }
}
