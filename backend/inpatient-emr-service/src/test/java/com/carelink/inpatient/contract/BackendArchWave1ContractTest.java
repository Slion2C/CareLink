package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.common.ClinicalIds;
import com.carelink.inpatient.application.common.JsonTextSupport;
import com.carelink.inpatient.application.common.WardAccessGuard;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 后端架构重构 Wave 1 门禁契约：
 * 1) Controller 严格分层：禁止引入 infrastructure.persistence.* 或 infrastructure.integration.*，DemoMockSandboxController 瘦身为薄壳；
 * 2) 零热点路径 new ObjectMapper()，零 System.out / System.err 裸输出；
 * 3) 清理遗留空壳包 application/charge；
 * 4) application/common 公共工具（ClinicalIds / WardAccessGuard / JsonTextSupport）行为与接入落地。
 */
class BackendArchWave1ContractTest {

    private static Path mainJavaRoot() {
        Path direct = Path.of("src/main/java/com/carelink/inpatient");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        return Path.of("backend/inpatient-emr-service/src/main/java/com/carelink/inpatient");
    }

    @Test
    void restControllersMustNotDependOnInfrastructurePersistenceOrIntegration() throws IOException {
        Path restDir = mainJavaRoot().resolve("interfaces/rest");
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.list(restDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (content.contains("infrastructure.persistence.")) {
                    violations.add(file.getFileName() + " references infrastructure.persistence.*");
                }
                if (content.contains("infrastructure.integration.")) {
                    violations.add(file.getFileName() + " references infrastructure.integration.*");
                }
            }
        }
        assertThat(violations).isEmpty();

        Path sandboxController = restDir.resolve("DemoMockSandboxController.java");
        int sandboxLines = Files.readAllLines(sandboxController, StandardCharsets.UTF_8).size();
        assertThat(sandboxLines)
                .as("DemoMockSandboxController 应抽离编排至 DemoMockSandboxService，仅保留薄壳路由")
                .isLessThanOrEqualTo(180);
    }

    @Test
    void productionCodeMustNotInstantiateObjectMapperDirectlyOrUseStdOutErr() throws IOException {
        Path root = mainJavaRoot();
        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
                String rel = root.relativize(file).toString().replace('\\', '/');
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (content.contains("new ObjectMapper(") && !rel.equals("infrastructure/json/SharedObjectMapper.java")) {
                    violations.add(rel + " contains new ObjectMapper(");
                }
                if (content.contains("System.out.") || content.contains("System.err.")) {
                    violations.add(rel + " contains System.out/err");
                }
            }
        }
        assertThat(violations).isEmpty();
        assertThat(Files.exists(root.resolve("application/charge")))
                .as("遗留空壳包 application/charge 应已清理")
                .isFalse();
    }

    @Test
    void sharedCommonUtilitiesWorkAndAreAdoptedAcrossServices() throws IOException {
        assertThat(ClinicalIds.parsePositiveId(" 12345 ", "申请单编号")).isEqualTo(12345L);
        assertThat(ClinicalIds.parseId(" 678 ", "执行计划编号")).isEqualTo(678L);
        assertThat(ClinicalIds.requiredText("  ok  ", "字段")).isEqualTo("ok");

        assertThatThrownBy(() -> ClinicalIds.parsePositiveId("  ", "申请单编号"))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("申请单编号不能为空");
        assertThatThrownBy(() -> ClinicalIds.parsePositiveId("0", "申请单编号"))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("申请单编号格式错误");
        assertThatThrownBy(() -> ClinicalIds.parseId("abc", "危急值编号"))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("危急值编号格式错误");

        WardEntity ward = new WardEntity();
        ward.setId(2001L);
        ward.setWardCode("W01");
        AuthenticatedActor allowed = new AuthenticatedActor(
                "3001", "王建军", Set.of(RoleCode.DOCTOR), Set.of("W01"), "1001", "DEMO_JWT");
        AuthenticatedActor denied = new AuthenticatedActor(
                "3002", "李医生", Set.of(RoleCode.DOCTOR), Set.of("W02"), "1001", "DEMO_JWT");

        assertThat(WardAccessGuard.canAccessWard(allowed, ward)).isTrue();
        assertThat(WardAccessGuard.canAccessWard(denied, ward)).isFalse();
        WardAccessGuard.assertWardAccess(allowed, ward, "无权访问该病区");
        assertThatThrownBy(() -> WardAccessGuard.assertWardAccess(denied, ward, "无权访问该病区"))
                .isInstanceOf(DomainExceptions.AccessDeniedForResourceException.class)
                .hasMessage("无权访问该病区");
        assertThatThrownBy(() -> WardAccessGuard.requireWard(null, null))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class)
                .hasMessage("病区不存在");

        assertThat(JsonTextSupport.unwrapJsonText(null)).isEqualTo("{}");
        assertThat(JsonTextSupport.unwrapJsonText("{\"a\":1}".getBytes(StandardCharsets.UTF_8))).isEqualTo("{\"a\":1}");
        assertThat(JsonTextSupport.unwrapJsonText("\"{\\\"a\\\":1}\"")).isEqualTo("{\"a\":1}");

        Path appRoot = mainJavaRoot().resolve("application");
        for (String rel : List.of(
                "allergy/AllergyService.java",
                "exam/ExamService.java",
                "exam/InpatientExamExecutionService.java",
                "safety/CriticalValueService.java",
                "safety/HandoverService.java"
        )) {
            assertThat(Files.readString(appRoot.resolve(rel), StandardCharsets.UTF_8))
                    .as(rel + " 应复用 ClinicalIds")
                    .contains("ClinicalIds.");
        }
        for (String rel : List.of(
                "bed/BedAllocationService.java",
                "config/WardAdvancedConfigService.java",
                "config/WardConfigService.java",
                "nursing/NursingCommandService.java",
                "nursing/NursingQueryService.java",
                "safety/CriticalValueService.java",
                "share/OpenShareService.java"
        )) {
            assertThat(Files.readString(appRoot.resolve(rel), StandardCharsets.UTF_8))
                    .as(rel + " 应复用 WardAccessGuard")
                    .contains("WardAccessGuard.");
        }
    }
}
