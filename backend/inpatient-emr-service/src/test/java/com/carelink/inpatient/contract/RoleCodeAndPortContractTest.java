package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AGY 领域边界契约红灯测试（严禁 Grok 删改断言）：
 * 验证 8 角色（7 住院/管理角色 + v2.0 患者自助角色 PATIENT）RBAC 权限边界、
 * PAY-C01 费用项类型映射、以及 7 个住院 AI 场景编码。
 */
class RoleCodeAndPortContractTest {

    @Test
    @DisplayName("8 角色 RBAC：ADMIN 与 PATIENT 严禁拥有病历签字/医嘱校对/加床审批权，过敏复核仅限医生三角色")
    void rbacSevenRolesBoundariesMustHold() {
        assertThat(RoleCode.values()).hasSize(8);
        assertThat(RoleCode.ADMIN.canSignEmr()).isFalse();
        assertThat(RoleCode.PATIENT.canSignEmr()).isFalse();
        assertThat(RoleCode.RESIDENT.canSignEmr()).isFalse();
        assertThat(RoleCode.ATTENDING.canSignEmr()).isTrue();
        assertThat(RoleCode.CHIEF.canSignEmr()).isTrue();

        assertThat(RoleCode.HEAD_NURSE.canApproveOverflowTemporaryBed()).isFalse();
        assertThat(RoleCode.PATIENT.canApproveOverflowTemporaryBed()).isFalse();
        assertThat(RoleCode.CHIEF.canApproveOverflowTemporaryBed()).isTrue();

        assertThat(RoleCode.NURSE.canVerifyOrder()).isTrue();
        assertThat(RoleCode.HEAD_NURSE.canVerifyOrder()).isTrue();
        assertThat(RoleCode.ADMIN.canVerifyOrder()).isFalse();
        assertThat(RoleCode.PATIENT.canVerifyOrder()).isFalse();

        assertThat(RoleCode.RESIDENT.isAllergyReviewer()).isTrue();
        assertThat(RoleCode.ATTENDING.isAllergyReviewer()).isTrue();
        assertThat(RoleCode.CHIEF.isAllergyReviewer()).isTrue();
        assertThat(RoleCode.NURSE.isAllergyReviewer()).isFalse();
        assertThat(RoleCode.HEAD_NURSE.isAllergyReviewer()).isFalse();
        assertThat(RoleCode.QC_OFFICER.isAllergyReviewer()).isFalse();
        assertThat(RoleCode.ADMIN.isAllergyReviewer()).isFalse();
        assertThat(RoleCode.PATIENT.isAllergyReviewer()).isFalse();
    }

    @Test
    @DisplayName("PAY-C01 费用项类型映射必须严格符合联合设计 02_服务间接口")
    void billingItemTypeMappingMustMatchJointContract() {
        assertThat(BillingPort.mapSourceTypeToPayItemType("BED_DAILY")).isEqualTo("BED_FEE");
        assertThat(BillingPort.mapSourceTypeToPayItemType("CARE_DAILY")).isEqualTo("CARE_FEE");
        assertThat(BillingPort.mapSourceTypeToPayItemType("ORDER_ITEM")).isEqualTo("TREATMENT_FEE");
        assertThat(BillingPort.mapSourceTypeToPayItemType("EXECUTION")).isEqualTo("TREATMENT_FEE");
        assertThat(BillingPort.mapSourceTypeToPayItemType("PROCEDURE")).isEqualTo("TREATMENT_FEE");
        assertThat(BillingPort.mapSourceTypeToPayItemType("OTHER")).isEqualTo("OTHER");
    }

    @Test
    @DisplayName("AI 住院场景必须完整定义 7 个联合设计 sceneCode")
    void inpatientAiScenesMustMatchJointContract() {
        assertThat(AiPort.InpatientAiScene.values())
                .extracting(Enum::name)
                .containsExactlyInAnyOrder(
                        "EMR_GENERATION",
                        "DOCTOR_INTENT",
                        "INPATIENT_DOCTOR_RANK",
                        "PATHWAY_RECOMMEND",
                        "ORDER_REVIEW",
                        "HANDOVER_SUMMARY",
                        "EMR_CHAT"
                );
    }
}
