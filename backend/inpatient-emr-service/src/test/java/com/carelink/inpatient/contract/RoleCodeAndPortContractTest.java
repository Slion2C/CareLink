package com.carelink.inpatient.contract;

import com.carelink.inpatient.infrastructure.integration.port.AiPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AGY 领域边界契约红灯测试（严禁 Grok 删改断言）：
 * 验证 7 角色 RBAC 权限边界、PAY-C01 费用项类型映射、以及 7 个住院 AI 场景编码。
 */
class RoleCodeAndPortContractTest {

    @Test
    @DisplayName("7 角色 RBAC：ADMIN 严禁拥有病历签字权，超上限加床仅 CHIEF 可审批")
    void rbacSevenRolesBoundariesMustHold() {
        assertThat(RoleCode.values()).hasSize(7);
        assertThat(RoleCode.ADMIN.canSignEmr()).isFalse();
        assertThat(RoleCode.RESIDENT.canSignEmr()).isFalse();
        assertThat(RoleCode.ATTENDING.canSignEmr()).isTrue();
        assertThat(RoleCode.CHIEF.canSignEmr()).isTrue();

        assertThat(RoleCode.HEAD_NURSE.canApproveOverflowTemporaryBed()).isFalse();
        assertThat(RoleCode.CHIEF.canApproveOverflowTemporaryBed()).isTrue();

        assertThat(RoleCode.NURSE.canVerifyOrder()).isTrue();
        assertThat(RoleCode.HEAD_NURSE.canVerifyOrder()).isTrue();
        assertThat(RoleCode.ADMIN.canVerifyOrder()).isFalse();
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
