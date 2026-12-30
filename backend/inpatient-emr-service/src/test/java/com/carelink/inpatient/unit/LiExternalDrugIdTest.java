package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiDrugAdapter;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiDrugPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 对李组开放处方查询（SH-RX-06）的药品 ID 口径：joint 返回李组目录 ID，
 * 沈组 10 头孢克肟 → 李组 6、沈组 6 布洛芬 → 李组 7、阿莫西林 5 → 5；
 * 无对应药品明确失败防串药；local-stub 恒等不变。
 */
class LiExternalDrugIdTest {

    @Test
    @DisplayName("joint 内部处方药品 ID 翻译为李组目录 ID")
    void jointTranslatesToLiCatalogId() {
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(null);
        assertThat(adapter.externalDrugId("5")).isEqualTo("5");
        assertThat(adapter.externalDrugId("10")).isEqualTo("6");
        assertThat(adapter.externalDrugId("6")).isEqualTo("7");
    }

    @Test
    @DisplayName("joint 无对应药品明确失败，不透传沈组 ID")
    void jointUnmappedFails() {
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(null);
        assertThatThrownBy(() -> adapter.externalDrugId("7"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
    }

    @Test
    @DisplayName("local-stub 药品 ID 恒等不变")
    void stubIdentity() {
        StubLiDrugPort stub = new StubLiDrugPort();
        assertThat(stub.externalDrugId("10")).isEqualTo("10");
        assertThat(stub.externalDrugId("6")).isEqualTo("6");
    }
}
