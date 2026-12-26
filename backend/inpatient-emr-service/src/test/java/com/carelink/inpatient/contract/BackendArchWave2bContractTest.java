package com.carelink.inpatient.contract;

import com.carelink.inpatient.application.exam.ExamService;
import com.carelink.inpatient.application.prescription.PrescriptionService;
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
 * 后端架构重构 Wave 2B 门禁契约：
 * 1) ExamService 从 2158 行拆为核心门面（<= 480 行、主构造 <= 12 依赖）+ ExamDomainSupport / ExamPaymentSyncService / ExamCancelService / ExamExecutionCallbackService；
 * 2) PrescriptionService 从 1717 行拆为核心门面（<= 560 行、主构造 <= 14 依赖）+ PrescriptionDomainSupport / PrescriptionArchiveService / PrescriptionPharmacyCallbackService；
 * 3) 两个主服务既有 public 方法签名 100% 保持不变，且共享锁注册表统一收口至各自的 DomainSupport。
 */
class BackendArchWave2bContractTest {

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
    void examServiceShouldBeDecomposedIntoFacadeAndCohesiveSubServices() throws IOException {
        Path examDir = appRoot().resolve("exam");
        assertThat(lineCount(examDir.resolve("ExamService.java"))).isLessThanOrEqualTo(480);
        assertThat(lineCount(examDir.resolve("ExamDomainSupport.java"))).isLessThanOrEqualTo(520);
        assertThat(lineCount(examDir.resolve("ExamPaymentSyncService.java"))).isLessThanOrEqualTo(560);
        assertThat(lineCount(examDir.resolve("ExamCancelService.java"))).isLessThanOrEqualTo(580);
        assertThat(lineCount(examDir.resolve("ExamExecutionCallbackService.java"))).isLessThanOrEqualTo(420);

        Constructor<?> primary = primarySpringConstructor(ExamService.class);
        assertThat(primary.getParameterCount())
                .as("ExamService 主构造器依赖应收敛到 <= 12")
                .isLessThanOrEqualTo(12);

        Set<String> publicMethods = Arrays.stream(ExamService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains(
                "listExamCatalog",
                "createExamOrder",
                "submitExamOrder",
                "syncPayment",
                "getExamOrder",
                "listByRegistration",
                "cancelExamOrder",
                "checkInExamRequest",
                "internalGetCheckIn",
                "internalExecution"
        );
    }

    @Test
    void prescriptionServiceShouldBeDecomposedIntoFacadeAndCohesiveSubServices() throws IOException {
        Path rxDir = appRoot().resolve("prescription");
        assertThat(lineCount(rxDir.resolve("PrescriptionService.java"))).isLessThanOrEqualTo(560);
        assertThat(lineCount(rxDir.resolve("PrescriptionDomainSupport.java"))).isLessThanOrEqualTo(520);
        assertThat(lineCount(rxDir.resolve("PrescriptionArchiveService.java"))).isLessThanOrEqualTo(400);
        assertThat(lineCount(rxDir.resolve("PrescriptionPharmacyCallbackService.java"))).isLessThanOrEqualTo(450);

        Constructor<?> primary = primarySpringConstructor(PrescriptionService.class);
        assertThat(primary.getParameterCount())
                .as("PrescriptionService 主构造器依赖应收敛到 <= 14")
                .isLessThanOrEqualTo(14);

        Set<String> publicMethods = Arrays.stream(PrescriptionService.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(publicMethods).contains(
                "createPrescription",
                "getPrescription",
                "listByRegistration",
                "cancelPrescription",
                "archivePrescriptionEmr",
                "checkInPrescription",
                "internalGetCheckIn",
                "internalGetPrescription",
                "updatePharmacyStatus"
        );
    }
}
