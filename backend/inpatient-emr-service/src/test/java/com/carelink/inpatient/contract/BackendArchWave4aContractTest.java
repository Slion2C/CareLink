package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.admission.AdmissionApplicationService;
import com.carelink.inpatient.application.discharge.DischargeService;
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
 * 后端架构重构 Stage 2A 门禁契约：
 * 拆分 AssistantClinicalFormatter / DemoMockScenarioRunner / DischargeService / AdmissionApplicationService，
 * 消除 4 个超 1000 行大类并保留既有对外 API 与单测兼容构造器。
 */
class BackendArchWave4aContractTest {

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
    void assistantFormatterAndDemoRunnerShouldBeUnderLimit() throws IOException {
        Path aiDir = mainRoot().resolve("application/ai");
        Path cfgDir = mainRoot().resolve("infrastructure/config");

        assertThat(lineCount(aiDir.resolve("AssistantClinicalFormatter.java"))).isLessThanOrEqualTo(620);
        assertThat(lineCount(aiDir.resolve("AssistantToolDataSanitizer.java"))).isLessThanOrEqualTo(580);
        assertThat(lineCount(cfgDir.resolve("DemoMockScenarioRunner.java"))).isLessThanOrEqualTo(660);
        assertThat(lineCount(cfgDir.resolve("DemoMockEmrSeedHelper.java"))).isLessThanOrEqualTo(540);
    }

    @Test
    void dischargeAndAdmissionServicesShouldBeDecomposedWithCompatConstructors() throws IOException {
        Path dischargeDir = mainRoot().resolve("application/discharge");
        Path admissionDir = mainRoot().resolve("application/admission");

        assertThat(lineCount(dischargeDir.resolve("DischargeService.java"))).isLessThanOrEqualTo(680);
        assertThat(lineCount(dischargeDir.resolve("DischargeRefundRecoveryService.java"))).isLessThanOrEqualTo(560);
        assertThat(lineCount(admissionDir.resolve("AdmissionApplicationService.java"))).isLessThanOrEqualTo(680);
        assertThat(lineCount(admissionDir.resolve("AdmissionAcceptOrchestrator.java"))).isLessThanOrEqualTo(560);

        assertThat(primarySpringConstructor(DischargeService.class).getParameterCount()).isLessThanOrEqualTo(12);
        assertThat(primarySpringConstructor(AdmissionApplicationService.class).getParameterCount()).isLessThanOrEqualTo(12);

        Set<String> dischargeMethods = Arrays.stream(DischargeService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(dischargeMethods).contains("initiate", "get", "getByEncounter", "complete", "cancel", "recoverRefund");

        Set<String> admissionMethods = Arrays.stream(AdmissionApplicationService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(admissionMethods).contains("create", "list", "get", "submit", "accept", "reject", "cancel");
    }
}
