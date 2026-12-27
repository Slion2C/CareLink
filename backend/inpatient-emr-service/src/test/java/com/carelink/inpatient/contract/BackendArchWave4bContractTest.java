package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.emr.EmrArchiveService;
import com.carelink.inpatient.application.emr.EmrCommandService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 后端架构重构 Stage 2B 门禁契约：
 * 1) 拆分最后 2 个超 1000 行大类（EmrCommandService / EmrArchiveService），保留既有 API 与单测兼容构造器；
 * 2) 全仓门禁：src/main/java 下所有生产 Java 文件均 <= 1000 行（彻底清零超千行巨型类）。
 */
class BackendArchWave4bContractTest {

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
    void emrCommandAndArchiveServicesShouldBeDecomposedWithCompatConstructors() throws IOException {
        Path emrDir = mainRoot().resolve("application/emr");
        assertThat(lineCount(emrDir.resolve("EmrCommandService.java"))).isLessThanOrEqualTo(680);
        assertThat(lineCount(emrDir.resolve("EmrReviewSignService.java"))).isLessThanOrEqualTo(660);
        assertThat(lineCount(emrDir.resolve("EmrArchiveService.java"))).isLessThanOrEqualTo(660);
        assertThat(lineCount(emrDir.resolve("EmrArchiveTokenAndExportService.java"))).isLessThanOrEqualTo(560);

        assertThat(primarySpringConstructor(EmrCommandService.class).getParameterCount()).isLessThanOrEqualTo(12);
        assertThat(primarySpringConstructor(EmrArchiveService.class).getParameterCount()).isLessThanOrEqualTo(12);

        Set<String> cmdMethods = Arrays.stream(EmrCommandService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(cmdMethods).contains(
                "createInpatient", "createOutpatient", "saveDraft", "amend",
                "submitReview", "withdrawReview", "sign", "qcReturn", "resolve", "validate");

        Set<String> archiveMethods = Arrays.stream(EmrArchiveService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(archiveMethods).contains("propose", "archive", "export", "download", "recoverPendingArchive");
    }

    @Test
    void noProductionJavaFileMayExceed1000Lines() throws IOException {
        Path root = mainRoot();
        List<String> oversized = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                int lines = Files.readAllLines(file, StandardCharsets.UTF_8).size();
                if (lines > 1000) {
                    oversized.add(root.relativize(file).toString().replace('\\', '/') + " (" + lines + " lines)");
                }
            }
        }
        assertThat(oversized)
                .as("全仓生产 Java 文件不得超过 1000 行")
                .isEmpty();
    }
}
