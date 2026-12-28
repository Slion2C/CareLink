package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.port.LiDrugPort;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiDrugAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.JointLiExamAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.LiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiDrugPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiExamPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 沈组 ↔ 李组主数据 ID 映射契约（2026-12-28 李组目录核对）：
 * 阿莫西林沈组 5 → 李组 5、头孢克肟沈组 10 → 李组 6、布洛芬沈组 6 → 李组 7；
 * 血常规 21 → 21、胸部CT平扫 35 → 35、腹部超声沈组 39 → 李组 36（不可开）。
 * joint 目录只展示李组已映射项目，未映射条目过滤。
 * 无对应药品（7 华法林 / 8 阿司匹林 / 9 奥司他韦）与检查（36 心电图 / 37 核磁 / 38 骨密度）
 * joint 下单本地拦截、不触 Feign；local-stub 行为不变。
 */
class LiMasterDataIdMappingContractTest {

    private static <T> RemoteEnvelope<T> ok(T data) {
        return new RemoteEnvelope<>(200, "ok", data, "t", "2026-12-28T00:00:00Z");
    }

    private static LiDrugPort.LiDrugItem liDrug(String id, String name) {
        return new LiDrugPort.LiDrugItem(id, name, "规格", new BigDecimal("10.00"),
                new BigDecimal("50"), "GROUP", true);
    }

    @Test
    @DisplayName("药品出站 ID：阿莫西林沈组5→李组5、布洛芬沈组6→李组7，详情响应反查回沈组 ID")
    void drugDetailTranslatesOutboundAndReverseMapsResponse() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(li);
        when(li.getDrug("5")).thenReturn(ok(liDrug("5", "阿莫西林胶囊")));
        when(li.getDrug("7")).thenReturn(ok(liDrug("7", "布洛芬缓释胶囊")));

        assertThat(adapter.getDrug("5").drugId()).isEqualTo("5");
        LiDrugPort.LiDrugItem ibuprofen = adapter.getDrug("6");
        assertThat(ibuprofen.drugId()).isEqualTo("6");
        assertThat(ibuprofen.drugName()).isEqualTo("布洛芬缓释胶囊");
        verify(li).getDrug("5");
        verify(li).getDrug("7");
    }

    @Test
    @DisplayName("库存预检/相互作用出站 ID 翻译（6→7），缺货与警告响应 ID 反查回沈组")
    void stockAndInteractionTranslateAndReverseMap() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(li);
        when(li.checkStock(any())).thenReturn(ok(new LiDrugPort.StockCheckResult(false, List.of(
                new LiDrugPort.ShortageItem("7", "布洛芬缓释胶囊", BigDecimal.TEN, BigDecimal.ONE)))));
        when(li.checkInteractions(any())).thenReturn(ok(new LiDrugPort.InteractionCheckResult(
                false, false, List.of(new LiDrugPort.InteractionWarning(
                        "5", "7", "MILD", "阿莫西林与布洛芬轻微相互作用")))));

        LiDrugPort.StockCheckResult stock = adapter.checkStock(List.of(
                new LiDrugPort.StockCheckItem("5", BigDecimal.ONE),
                new LiDrugPort.StockCheckItem("6", BigDecimal.TEN)));
        ArgumentCaptor<LiDrugPort.StockCheckRequest> stockCaptor =
                ArgumentCaptor.forClass(LiDrugPort.StockCheckRequest.class);
        verify(li).checkStock(stockCaptor.capture());
        assertThat(stockCaptor.getValue().items())
                .extracting(LiDrugPort.StockCheckItem::drugId)
                .containsExactly("5", "7");
        assertThat(stock.shortageItems().get(0).drugId()).isEqualTo("6");

        LiDrugPort.InteractionCheckResult interactions = adapter.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("5", "阿莫西林胶囊"),
                new LiDrugPort.InteractionCheckItem("6", "布洛芬缓释胶囊")));
        ArgumentCaptor<LiInternalFeignClient.LiInteractionCheckRequest> interactionCaptor =
                ArgumentCaptor.forClass(LiInternalFeignClient.LiInteractionCheckRequest.class);
        verify(li).checkInteractions(interactionCaptor.capture());
        assertThat(interactionCaptor.getValue().drugIds()).containsExactly("5", "7");
        assertThat(interactions.warnings().get(0).drugId()).isEqualTo("5");
        assertThat(interactions.warnings().get(0).relatedDrugId()).isEqualTo("6");
    }

    @Test
    @DisplayName("药品目录只展示李组三药：李组6头孢克肟→沈组10、7布洛芬→沈组6，未映射过滤")
    void drugCatalogReverseMapsAndFiltersUnmapped() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(li);
        when(li.listDrugs(null)).thenReturn(ok(new LiInternalFeignClient.DrugList(List.of(
                liDrug("5", "阿莫西林胶囊"),
                liDrug("6", "头孢克肟胶囊"),
                liDrug("7", "布洛芬缓释胶囊"),
                liDrug("99", "李组未映射药品")))));
        when(li.getDrug("6")).thenReturn(ok(liDrug("6", "头孢克肟胶囊")));

        List<LiDrugPort.LiDrugItem> drugs = adapter.listDrugs(null);
        assertThat(drugs).extracting(LiDrugPort.LiDrugItem::drugId)
                .containsExactly("5", "10", "6");
        assertThat(drugs).allMatch(LiDrugPort.LiDrugItem::isEnabled);
        // 头孢克肟详情：沈组 10 出站翻译李组 6，响应反查回沈组 10
        assertThat(adapter.getDrug("10").drugId()).isEqualTo("10");
        assertThat(adapter.getDrug("10").drugName()).isEqualTo("头孢克肟胶囊");
        verify(li, org.mockito.Mockito.times(2)).getDrug("6");
    }

    @Test
    @DisplayName("检查目录只展示李组三项：腹部超声李组36→沈组39保留不可开，未映射过滤")
    void examCatalogFiltersUnmappedAndKeepsUltrasoundUnorderable() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);
        LiExamPort.PortPage<LiExamPort.MedicalTechItem> page = new LiExamPort.PortPage<>(List.of(
                new LiExamPort.MedicalTechItem("21", "血常规", "INSPECTION",
                        new BigDecimal("25.00"), "LAB", "1001", true, true, null),
                new LiExamPort.MedicalTechItem("35", "胸部CT平扫", "CHECK",
                        new BigDecimal("280.00"), "CT", "1001", true, true, null),
                new LiExamPort.MedicalTechItem("36", "腹部超声", "CHECK",
                        new BigDecimal("120.00"), "US", "1001", true, false, "ALL_OFF_DUTY"),
                new LiExamPort.MedicalTechItem("99", "李组未映射项目", "CHECK",
                        new BigDecimal("10.00"), "CT", "1001", true, true, null)), 1, 20, 4);
        when(li.listMedicalTechnologies(null, null, null, 1, 20)).thenReturn(ok(page));
        when(li.getMedicalTechnology("36")).thenReturn(ok(new LiExamPort.MedicalTechItem(
                "36", "腹部超声", "CHECK", new BigDecimal("120.00"), "US", "1001",
                true, false, "ALL_OFF_DUTY")));

        LiExamPort.PortPage<LiExamPort.MedicalTechItem> listed =
                adapter.listMedicalTechnologies(null, null, null, 1, 20);
        assertThat(listed.items()).extracting(LiExamPort.MedicalTechItem::medicalTechnologyId)
                .containsExactly("21", "35", "39");
        assertThat(listed.total()).isEqualTo(3);
        LiExamPort.MedicalTechItem ultrasound = listed.items().get(2);
        assertThat(ultrasound.techName()).isEqualTo("腹部超声");
        assertThat(ultrasound.isOrderable()).isFalse();
        assertThat(ultrasound.unavailableReason()).isEqualTo("ALL_OFF_DUTY");
        // 腹部超声详情：沈组 39 出站翻译李组 36，响应反查回沈组 39 且仍不可开
        LiExamPort.MedicalTechItem detail = adapter.getMedicalTechnology("39");
        assertThat(detail.medicalTechnologyId()).isEqualTo("39");
        assertThat(detail.isOrderable()).isFalse();
        verify(li).getMedicalTechnology("36");
    }

    @Test
    @DisplayName("无对应药品 joint 下单拦截：华法林/阿司匹林/奥司他韦中文提示且不触 Feign")
    void unmappedDrugsBlockedBeforeFeign() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiDrugAdapter adapter = new JointLiDrugAdapter(li);

        assertThatThrownBy(() -> adapter.getDrug("7"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("华法林钠片")
                .hasMessageContaining("无对应药品")
                .hasMessageContaining("暂不可开立");
        assertThatThrownBy(() -> adapter.checkStock(List.of(
                new LiDrugPort.StockCheckItem("8", BigDecimal.ONE))))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("阿司匹林肠溶片");
        assertThatThrownBy(() -> adapter.checkInteractions(List.of(
                new LiDrugPort.InteractionCheckItem("9", "奥司他韦胶囊"))))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("奥司他韦胶囊");
        // 混合下单含一项无对应即整体拦截，已映射项也不先发李组
        assertThatThrownBy(() -> adapter.checkStock(List.of(
                new LiDrugPort.StockCheckItem("6", BigDecimal.ONE),
                new LiDrugPort.StockCheckItem("7", BigDecimal.ONE))))
                .isInstanceOf(DomainExceptions.StateConflictException.class);
        verifyNoInteractions(li);
    }

    @Test
    @DisplayName("检查出站 ID：血常规21→21、胸部CT平扫35→35（详情与执行推送）")
    void examDetailAndPushTranslate() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);
        when(li.getMedicalTechnology("21")).thenReturn(ok(new LiExamPort.MedicalTechItem(
                "21", "血常规", "INSPECTION", new BigDecimal("25.00"), "LAB", "1001", true)));
        when(li.getMedicalTechnology("35")).thenReturn(ok(new LiExamPort.MedicalTechItem(
                "35", "胸部CT平扫", "CHECK", new BigDecimal("260.00"), "CT", "1001", true)));
        when(li.pushExamExecution(eq("idem-map-1"), any())).thenReturn(ok(
                new LiExamPort.ExamExecutionPushResult("7001", List.of("701", "702"))));

        assertThat(adapter.getMedicalTechnology("21").medicalTechnologyId()).isEqualTo("21");
        assertThat(adapter.getMedicalTechnology("35").medicalTechnologyId()).isEqualTo("35");
        verify(li).getMedicalTechnology("21");
        verify(li).getMedicalTechnology("35");

        adapter.pushExamExecution(new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO-1", "60001", "10001", "3001", "PAY-1", "PAID",
                List.of(
                        new LiExamPort.ExamExecutionItem("701", "21", "INSPECTION", "排查感染",
                                "血常规", new BigDecimal("25.00"), BigDecimal.ONE),
                        new LiExamPort.ExamExecutionItem("702", "35", "CHECK", "排查肺炎",
                                "胸部CT平扫", new BigDecimal("260.00"), BigDecimal.ONE))),
                "idem-map-1");
        ArgumentCaptor<LiExamPort.ExamExecutionPushRequest> captor =
                ArgumentCaptor.forClass(LiExamPort.ExamExecutionPushRequest.class);
        verify(li).pushExamExecution(eq("idem-map-1"), captor.capture());
        assertThat(captor.getValue().items())
                .extracting(LiExamPort.ExamExecutionItem::medicalTechnologyId)
                .containsExactly("21", "35");
    }

    @Test
    @DisplayName("无对应检查 joint 下单拦截：心电图/核磁/骨密度中文提示且不触 Feign（含已支付推送）")
    void unmappedExamsBlockedBeforeFeign() {
        LiInternalFeignClient li = mock(LiInternalFeignClient.class);
        JointLiExamAdapter adapter = new JointLiExamAdapter(li);

        assertThatThrownBy(() -> adapter.getMedicalTechnology("36"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("心电图")
                .hasMessageContaining("无对应项目")
                .hasMessageContaining("暂不可开立");
        assertThatThrownBy(() -> adapter.getMedicalTechnology("37"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("核磁共振");
        assertThatThrownBy(() -> adapter.getMedicalTechnology("38"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("骨密度测定");
        assertThatThrownBy(() -> adapter.pushExamExecution(new LiExamPort.ExamExecutionPushRequest(
                "7001", "EO-1", "60001", "10001", "3001", "PAY-1", "PAID",
                List.of(new LiExamPort.ExamExecutionItem("701", "36", "CHECK", "胸痛排查",
                        "心电图", new BigDecimal("45.00"), BigDecimal.ONE))),
                "idem-map-blocked"))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("心电图");
        verifyNoInteractions(li);
    }

    @Test
    @DisplayName("local-stub 行为不变：华法林/心电图仍可查，不经映射拦截")
    void localStubUnchanged() {
        StubLiDrugPort drugPort = new StubLiDrugPort();
        assertThat(drugPort.getDrug("7").drugName()).isEqualTo("华法林钠片");
        assertThat(drugPort.getDrug("6").drugName()).isEqualTo("布洛芬缓释胶囊");

        StubLiExamPort examPort = new StubLiExamPort();
        assertThat(examPort.getMedicalTechnology("36").techName()).isEqualTo("心电图");
        assertThat(examPort.getMedicalTechnology("21").techName()).isEqualTo("血常规");
    }
}
