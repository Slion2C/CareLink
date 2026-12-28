package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiDrugAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiDrugPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Wave 7C-1 LiDrugPort 回归：Joint 本地校验不触 Feign、null 响应 fail-closed、
 * 库存预检只读与重复 drugId 合计、停用药品、未知组合 unchecked=true。
 */
class LiDrugPortRegressionTest {

    @Test
    @DisplayName("JointLiDrugAdapter 非法入参本地 400 且不触发 Feign")
    void jointAdapterValidatesLocallyWithoutCallingFeign() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(li);

        assertThatThrownBy(() -> adapter.getDrug(" "))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkStock(null))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkStock(List.of()))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkStock(java.util.Arrays.asList((LiDrugPort.StockCheckItem) null)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkStock(List.of(new LiDrugPort.StockCheckItem(" ", BigDecimal.ONE))))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkStock(List.of(new LiDrugPort.StockCheckItem("5", null))))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkStock(List.of(new LiDrugPort.StockCheckItem("5", BigDecimal.ZERO))))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkStock(List.of(new LiDrugPort.StockCheckItem("5", new BigDecimal("-1")))))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkInteractions(null))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkInteractions(List.of()))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkInteractions(
                java.util.Arrays.asList((LiDrugPort.InteractionCheckItem) null)))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> adapter.checkInteractions(
                List.of(new LiDrugPort.InteractionCheckItem(" ", "药"))))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        verifyNoInteractions(li);
    }

    @Test
    @DisplayName("JointLiDrugAdapter 远端解包 null 响应 fail-closed 424，异常统一映射 424")
    void jointAdapterFailsClosedOnNullDataAndRuntimeErrors() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(li);

        when(li.checkStock(any())).thenReturn(
                new RemoteEnvelope<>(200, "ok", null, "t", "2026-12-21T00:00:00Z"));
        assertThatThrownBy(() -> adapter.checkStock(List.of(new LiDrugPort.StockCheckItem("5", BigDecimal.ONE))))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        when(li.checkInteractions(any())).thenReturn(
                new RemoteEnvelope<>(200, "ok", null, "t", "2026-12-21T00:00:00Z"));
        assertThatThrownBy(() -> adapter.checkInteractions(
                List.of(new LiDrugPort.InteractionCheckItem("5", "阿莫西林胶囊"))))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        // 正常解包路径
        LiDrugPort.LiDrugItem item = new LiDrugPort.LiDrugItem(
                "5", "阿莫西林胶囊", "0.25g*24粒", new BigDecimal("18.00"),
                new BigDecimal("100"), "BETA_LACTAM", true);
        when(li.getDrug("5")).thenReturn(new RemoteEnvelope<>(200, "ok", item, "t", "2026-12-21T00:00:00Z"));
        assertThat(adapter.getDrug(" 5 ").drugId()).isEqualTo("5");

        when(li.listDrugs("阿莫西林")).thenReturn(
                new RemoteEnvelope<>(200, "ok", new LiInternalFeignClient.DrugList(List.of(item)), "t", "2026-12-21T00:00:00Z"));
        assertThat(adapter.listDrugs(" 阿莫西林 ")).hasSize(1);

        // 布洛芬沈组6→李组7 出站，远端异常统一映射 424
        org.mockito.Mockito.doThrow(new IllegalStateException("feign timeout")).when(li).getDrug("7");
        assertThatThrownBy(() -> adapter.getDrug("6"))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        // 未映射药品本地拦截（主数据映射），不把沈组 ID 发给李组
        assertThatThrownBy(() -> adapter.getDrug("40404"))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        verify(li, never()).getDrug("40404");
        verify(li, never()).getDrug(" ");
    }

    @Test
    @DisplayName("StubLiDrugPort：重复 drugId 库存合计校验且绝不扣减库存，停用药品缺货，未知/999 明确异常")
    void stubStockCheckAggregatesDuplicatesAndNeverMutatesStock() {
        StubLiDrugPort port = new StubLiDrugPort();
        port.resetCatalog();

        // 同一 drugId 重复出现按合计数量校验：9 号库存 1，需求 0.6 + 0.8 = 1.4 不足
        LiDrugPort.StockCheckResult shortage = port.checkStock(List.of(
                new LiDrugPort.StockCheckItem("9", new BigDecimal("0.6")),
                new LiDrugPort.StockCheckItem("9", new BigDecimal("0.8"))
        ));
        assertThat(shortage.enough()).isFalse();
        assertThat(shortage.shortageItems()).hasSize(1);
        assertThat(shortage.shortageItems().get(0).drugId()).isEqualTo("9");
        assertThat(shortage.shortageItems().get(0).drugNumber()).isEqualByComparingTo("1.4");
        assertThat(shortage.shortageItems().get(0).stockQuantity()).isEqualByComparingTo("1");
        assertThat(port.stockOf("9")).isEqualByComparingTo("1");

        // 库存充足时也只读不扣减
        LiDrugPort.StockCheckResult enough = port.checkStock(List.of(
                new LiDrugPort.StockCheckItem("5", new BigDecimal("2")),
                new LiDrugPort.StockCheckItem("5", new BigDecimal("3"))
        ));
        assertThat(enough.enough()).isTrue();
        assertThat(enough.shortageItems()).isEmpty();
        assertThat(port.stockOf("5")).isEqualByComparingTo("100");

        // setStock/resetCatalog 测试辅助与恢复默认
        port.setStock("5", new BigDecimal("3"));
        assertThat(port.checkStock(List.of(new LiDrugPort.StockCheckItem("5", new BigDecimal("4")))).enough()).isFalse();
        port.resetCatalog();
        assertThat(port.stockOf("5")).isEqualByComparingTo("100");

        // 停用药品 99：checkStock 视为不可发（stockQuantity=0），getDrug 返回 enabled=false
        LiDrugPort.StockCheckResult disabled = port.checkStock(List.of(
                new LiDrugPort.StockCheckItem("99", BigDecimal.ONE)));
        assertThat(disabled.enough()).isFalse();
        assertThat(disabled.shortageItems()).hasSize(1);
        assertThat(disabled.shortageItems().get(0).stockQuantity()).isEqualByComparingTo("0");
        assertThat(port.getDrug("99").enabled()).isFalse();

        // 未知/故障药品
        assertThatThrownBy(() -> port.checkStock(List.of(new LiDrugPort.StockCheckItem("40404", BigDecimal.ONE))))
                .isInstanceOf(DomainExceptions.ResourceNotFoundException.class);
        assertThatThrownBy(() -> port.checkStock(List.of(new LiDrugPort.StockCheckItem("999", BigDecimal.ONE))))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);
        assertThatThrownBy(() -> port.getDrug(" "))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThat(port.getDrug("99").drugName()).contains("停用");
    }

    @Test
    @DisplayName("StubLiDrugPort：listDrugs 启用过滤与大小写不敏感匹配，相互作用阻断/未知 unchecked=true/安全组合")
    void stubCatalogAndInteractionSafety() {
        StubLiDrugPort port = new StubLiDrugPort();
        port.resetCatalog();

        List<LiDrugPort.LiDrugItem> all = port.listDrugs(null);
        assertThat(all).hasSize(5);
        assertThat(all).noneMatch(item -> "99".equals(item.drugId()));
        assertThat(port.listDrugs("beta_lactam")).extracting(LiDrugPort.LiDrugItem::drugId).containsExactly("5");
        assertThat(port.listDrugs("5")).extracting(LiDrugPort.LiDrugItem::drugId).containsExactly("5");
        assertThat(port.listDrugs("不存在的关键词")).isEmpty();

        LiDrugPort.InteractionCheckResult blocked = port.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("7", "华法林钠片"),
                new LiDrugPort.InteractionCheckItem("8", "阿司匹林肠溶片")
        ));
        assertThat(blocked.unchecked()).isFalse();
        assertThat(blocked.blocked()).isTrue();
        assertThat(blocked.warnings()).anyMatch(w -> "HIGH".equals(w.severity()));

        LiDrugPort.InteractionCheckResult unknown = port.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林胶囊"),
                new LiDrugPort.InteractionCheckItem("88888", "院外未收录新药")
        ));
        assertThat(unknown.unchecked()).isTrue();
        assertThat(unknown.blocked()).isFalse();

        LiDrugPort.InteractionCheckResult safe = port.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林胶囊"),
                new LiDrugPort.InteractionCheckItem("6", "布洛芬缓释胶囊")
        ));
        assertThat(safe.unchecked()).isFalse();
        assertThat(safe.blocked()).isFalse();
        assertThat(safe.warnings()).isEmpty();

        assertThatThrownBy(() -> port.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("999", "故障"))))
                .isInstanceOf(DomainExceptions.ExternalServiceException.class);

        // null 集合 compact constructor 兜底
        assertThat(new LiDrugPort.StockCheckResult(false, null).shortageItems()).isEmpty();
        assertThat(new LiDrugPort.InteractionCheckResult(true, false, null).warnings()).isEmpty();
    }
}
