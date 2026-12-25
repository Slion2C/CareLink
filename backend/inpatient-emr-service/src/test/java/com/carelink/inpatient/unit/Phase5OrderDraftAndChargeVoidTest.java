package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.OrderDraftTextParser;
import com.carelink.inpatient.application.ai.OrderItemPriceCatalog;
import com.carelink.inpatient.application.ai.OrderDraftTextParser.ParsedDraft;
import com.carelink.inpatient.application.discharge.ChargeVoidPolicy;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 5 纯规则单测：批量长期医嘱草稿解析 + 未执行退费口径。
 * 解析只出草稿字段不落库；退费仅作废 UNBILLED，已提交/已结算不退只记录。
 */
class Phase5OrderDraftAndChargeVoidTest {

    @Test
    @DisplayName("输液 Q8H 5天：长期医嘱草稿含频次码与疗程")
    void parsesInfusionQ8hFiveDays() {
        assertThat(OrderDraftTextParser.looksLikeOrder("输液 Q8H 5天")).isTrue();
        ParsedDraft draft = OrderDraftTextParser.parse("输液 Q8H 5天");
        assertThat(draft.itemName()).isEqualTo("输液");
        assertThat(draft.orderType()).isEqualTo("LONG");
        assertThat(draft.routeCode()).isEqualTo("IVGTT");
        assertThat(draft.frequencyCode()).isEqualTo("Q8H");
        assertThat(draft.durationDays()).isEqualTo(5);
    }

    @Test
    @DisplayName("输液5天：无频次码也识别为长期医嘱并解析疗程")
    void parsesInfusionFiveDaysWithoutFrequency() {
        ParsedDraft draft = OrderDraftTextParser.parse("输液5天");
        assertThat(draft.itemName()).isEqualTo("输液");
        assertThat(draft.orderType()).isEqualTo("LONG");
        assertThat(draft.frequencyCode()).isEmpty();
        assertThat(draft.durationDays()).isEqualTo(5);
    }

    @Test
    @DisplayName("中文频次/疗程与带药名输液")
    void parsesChineseFrequencyAndDuration() {
        ParsedDraft nightly = OrderDraftTextParser.parse("口服阿司匹林每晚五天");
        assertThat(nightly.frequencyCode()).isEqualTo("QN");
        assertThat(nightly.durationDays()).isEqualTo(5);
        assertThat(nightly.orderType()).isEqualTo("LONG");

        ParsedDraft named = OrderDraftTextParser.parse("头孢曲松输液每8小时3天");
        assertThat(named.itemName()).isEqualTo("头孢曲松");
        assertThat(named.frequencyCode()).isEqualTo("Q8H");
        assertThat(named.durationDays()).isEqualTo(3);

        assertThat(OrderDraftTextParser.parse("输液 Q4H 两天").frequencyCode()).isEqualTo("Q4H");
        assertThat(OrderDraftTextParser.parse("输液 Q4H 两天").durationDays()).isEqualTo(2);
        assertThat(OrderDraftTextParser.parse("肌注 Q6H 1天").frequencyCode()).isEqualTo("Q6H");
        assertThat(OrderDraftTextParser.parse("口服 Q12H 十五天").durationDays()).isEqualTo(15);
        assertThat(OrderDraftTextParser.parse("输液隔日7天").frequencyCode()).isEqualTo("QOD");
    }

    @Test
    @DisplayName("临时/备用不被疗程误判，超范围疗程与非法频次剔除")
    void keepsStatAndPrnAndRejectsInvalidValues() {
        assertThat(OrderDraftTextParser.parse("开立氯化钠临时医嘱").orderType()).isEqualTo("STAT");
        assertThat(OrderDraftTextParser.parse("口服退热药备用医嘱").orderType()).isEqualTo("PRN");
        assertThat(OrderDraftTextParser.durationDaysOf("输液31天")).isNull();
        assertThat(OrderDraftTextParser.durationDaysOf("输液0天")).isNull();
        assertThat(OrderDraftTextParser.validFrequency("q8h")).isEqualTo("Q8H");
        assertThat(OrderDraftTextParser.validFrequency("Q5H")).isEmpty();
        assertThat(OrderDraftTextParser.validFrequency(null)).isEmpty();
        assertThat(OrderDraftTextParser.validDurationDays("5")).isEqualTo(5);
        assertThat(OrderDraftTextParser.validDurationDays(31)).isNull();
        assertThat(OrderDraftTextParser.validDurationDays("abc")).isNull();
    }

    @Test
    @DisplayName("草稿价格目录：生理盐水别名匹配带价，未知项目不匹配")
    void priceCatalogMatchesByAlias() {
        OrderItemPriceCatalog.Entry saline = OrderItemPriceCatalog.match("生理盐水");
        assertThat(saline).isNotNull();
        assertThat(saline.itemCode()).isEqualTo("XY-NS109");
        assertThat(saline.unit()).isEqualTo("瓶");
        assertThat(saline.unitPrice()).isEqualByComparingTo("4.5");
        assertThat(saline.routeCode()).isEqualTo("IVGTT");
        assertThat(OrderItemPriceCatalog.match("不存在的项目xyz")).isNull();
        assertThat(OrderItemPriceCatalog.match("")).isNull();
        // 带药名输液途径为静脉滴注，不是静脉注射
        assertThat(OrderDraftTextParser.parse("生理盐水输液 Q8H 5天").routeCode()).isEqualTo("IVGTT");
        assertThat(OrderDraftTextParser.parse("生理盐水输液 Q8H 5天").itemName()).isEqualTo("生理盐水");
    }

    @Test
    @DisplayName("未提交费用作废退费不删行；已提交/已结算不退只记录；已作废不重复处理")
    void chargeVoidPolicyByStatus() {
        InpatientChargeItemEntity unbilled = charge("UNBILLED");
        assertThat(ChargeVoidPolicy.apply(unbilled, "跳过未执行", 7L))
                .isEqualTo(ChargeVoidPolicy.Outcome.VOIDED);
        assertThat(unbilled.getStatus()).isEqualTo("VOID");
        assertThat(unbilled.getVoidReason()).isEqualTo("跳过未执行");
        assertThat(unbilled.getUpdatedBy()).isEqualTo(7L);

        for (String status : new String[]{"SUBMITTED", "SETTLED"}) {
            InpatientChargeItemEntity row = charge(status);
            assertThat(ChargeVoidPolicy.apply(row, "跳过未执行", 7L))
                    .isEqualTo(ChargeVoidPolicy.Outcome.RECORDED_NOT_REFUNDED);
            assertThat(row.getStatus()).isEqualTo(status);
            assertThat(row.getVoidReason()).contains("未自动退费");
            // 同一记录重复应用不重复改行（幂等）。
            assertThat(ChargeVoidPolicy.apply(row, "跳过未执行", 7L))
                    .isEqualTo(ChargeVoidPolicy.Outcome.UNCHANGED);
        }

        InpatientChargeItemEntity voided = charge("VOID");
        assertThat(ChargeVoidPolicy.apply(voided, "跳过未执行", 7L))
                .isEqualTo(ChargeVoidPolicy.Outcome.UNCHANGED);
        assertThat(voided.getVoidReason()).isNull();
    }

    private static InpatientChargeItemEntity charge(String status) {
        InpatientChargeItemEntity row = new InpatientChargeItemEntity();
        row.setId(99L);
        row.setStatus(status);
        return row;
    }
}
