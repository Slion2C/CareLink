package com.carelink.inpatient.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AGY Wave 7D-2 三组联合设计 v2.0 及后续增量全量端点覆盖审计契约测试：
 * 校验沈组 v2.0 基线 150 个三组联合契约接口（v1.4 120 + Wave 7A~7C 30）+ H-02b = 151 业务端点全部注册，
 * 并锁定含后续增量（助手/病历时间轴/推荐/护理评估/门诊叫号恢复与到诊/皮试与撤回审签/医生确认与拒接/药品目录透传）共 189 个业务端点。
 */
@SpringBootTest
@ActiveProfiles("test")
class ThreeGroupV2ReleaseAuditContractTest {

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    @DisplayName("全量业务端点覆盖审计：v2.0 151 基线 + 增量共 189 个业务端点全部准确注册，Wave 7 全部 30 个增量端点无遗漏")
    void shouldRegisterAllThreeGroupV2BusinessEndpoints() {
        Set<String> businessRoutes = new HashSet<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            for (String pattern : info.getPatternValues()) {
                boolean isBusinessPrefix = pattern.startsWith("/api/inpatient/v1")
                        || pattern.startsWith("/open/inpatient/v1")
                        || pattern.startsWith("/internal/inpatient/v1")
                        || pattern.startsWith("/internal/shen/v1");
                if (!isBusinessPrefix) {
                    continue;
                }
                if (pattern.equals("/api/inpatient/v1/health")
                        || pattern.startsWith("/api/inpatient/v1/demo-auth")) {
                    continue;
                }
                if (info.getMethodsCondition().getMethods().isEmpty()) {
                    businessRoutes.add("ANY " + pattern);
                } else {
                    info.getMethodsCondition().getMethods()
                            .forEach(method -> businessRoutes.add(method.name() + " " + pattern));
                }
            }
        }

        // 165（既有基线）+ N-06 完成接诊 (1) + Phase1 申请级床位/医生推荐 (1)
        // + Phase2 跨病区调配推荐 (1) + Phase4 护理级别分期评估 (2) + 按病情服务推荐/确认 (2)
        // + Phase5 住院检查/检验回写 (1) + N-07 过号恢复 (1) + N-08 确认到诊 (1) = 精确共 176 个业务端点（+ 按挂号恢复检查单列表 1）
        assertThat(businessRoutes).hasSize(192); // 191 + POST /api/inpatient/v1/outpatient-visits/{registrationId}/prescriptions/advice 处方保存前审核建议 (1)
        assertThat(businessRoutes).contains(
                "GET /api/inpatient/v1/auth/me",
                "GET /internal/shen/v1/pharmacy-check-ins",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/prescriptions/advice",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/complete",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/restore-skipped",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/confirm-arrival");

        // 逐一断言 Wave 7A~7C 全部 30 个三组联合增量接口（6 过敏 + 5 叫号 + 8 检查 + 11 处方与病历共享）
        assertThat(businessRoutes).contains(
                // Wave 7A: ALG-01~05 + SH-EMR-01 (6)
                "GET /api/inpatient/v1/patients/{patientId}/allergies",
                "POST /api/inpatient/v1/patients/{patientId}/allergies",
                "PATCH /api/inpatient/v1/patients/{patientId}/allergies/review",
                "PATCH /api/inpatient/v1/patients/{patientId}/allergies/{allergyId}",
                "GET /api/inpatient/v1/patients/{patientId}/allergies/history",
                "GET /internal/shen/v1/patients/{patientId}/allergies",

                // Wave 7B-1: N-01~05 (5)
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/check-in",
                "GET /api/inpatient/v1/outpatient-visits/call-queue",
                "POST /api/inpatient/v1/outpatient-visits/call-next",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/call",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/skip",

                // Wave 7B-2: SH-EXAM-01~06 + SH-CHK-01~02 (8) + LI-CAT-01 可开状态只读目录透传 (1)
                "GET /api/inpatient/v1/exam-orders/catalog",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/exam-orders",
                "POST /api/inpatient/v1/exam-orders/{examOrderId}/submit",
                "POST /api/inpatient/v1/exam-orders/{examOrderId}/sync-payment",
                "GET /api/inpatient/v1/exam-orders/{examOrderId}",
                "GET /api/inpatient/v1/outpatient-visits/{registrationId}/exam-orders",
                "POST /internal/shen/v1/exam-requests/{examRequestId}/execution",
                "POST /api/inpatient/v1/exam-orders/{examOrderId}/cancel",
                "POST /api/inpatient/v1/exam-requests/{examRequestId}/check-in",
                "GET /internal/shen/v1/exam-requests/{examRequestId}/check-in",

                // Wave 7C-1: SH-EMR-02~03 (2)
                "GET /internal/shen/v1/outpatient-visits/{registrationId}/emr-summary",
                "GET /internal/shen/v1/patients/{patientId}/emr-history",

                // Wave 7C-2: SH-RX-01~07 + SH-CHK-03~04 (9) + LI-DRUG-01 药房目录只读透传 (1)
                "GET /api/inpatient/v1/prescriptions/drugs",
                "POST /api/inpatient/v1/outpatient-visits/{registrationId}/prescriptions",
                "GET /api/inpatient/v1/prescriptions/{prescriptionId}",
                "GET /api/inpatient/v1/outpatient-visits/{registrationId}/prescriptions",
                "POST /api/inpatient/v1/prescriptions/{prescriptionId}/cancel",
                "POST /api/inpatient/v1/prescriptions/{prescriptionId}/archive-emr",
                "GET /internal/shen/v1/prescriptions/{prescriptionNo}",
                "POST /internal/shen/v1/prescriptions/{prescriptionNo}/pharmacy-status",
                "POST /api/inpatient/v1/prescriptions/{prescriptionNo}/check-in",
                "GET /internal/shen/v1/prescriptions/{prescriptionNo}/check-in",

                // Wave 5 补充 H-02b (1)
                "GET /api/inpatient/v1/encounters/{encounterId}/discharge",

                // PR #17 补充入院申请按患者反查今日门诊挂号 (1)
                "GET /api/inpatient/v1/outpatient-visits/by-patient",

                // 电子病历按当前医生患者盒子与患者个人跨就诊病历时间轴 (2)
                "GET /api/inpatient/v1/emr-patients",
                "GET /api/inpatient/v1/patients/{patientId}/emr-timeline",

                // Phase 1 入院申请级床位/医生组合推荐 (1)
                "POST /api/inpatient/v1/admission-applications/{applicationId}/placement-recommendations",

                // Phase 2 跨病区调配推荐 (1)
                "POST /api/inpatient/v1/encounters/{encounterId}/transfer-recommendations",

                // Phase 4 护理级别分期评估 + 按病情服务推荐/确认 (4)
                "POST /api/inpatient/v1/encounters/{encounterId}/care-level-assessments",
                "GET /api/inpatient/v1/encounters/{encounterId}/care-level-assessments",
                "POST /api/inpatient/v1/encounters/{encounterId}/service-recommendations",
                "POST /api/inpatient/v1/encounters/{encounterId}/service-recommendations/confirm",

                // Phase 5 住院检查/检验执行回写 (1)
                "POST /internal/shen/v1/inpatient-order-plans/{planId}/exam-execution"
        );
    }
}
