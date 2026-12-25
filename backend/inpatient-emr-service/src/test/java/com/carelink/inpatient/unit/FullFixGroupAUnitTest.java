package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModels.IntentAction;
import com.carelink.inpatient.application.ai.DoctorIntentService;
import com.carelink.inpatient.application.ai.OrderDraftTextParser;
import com.carelink.inpatient.application.ai.OrderItemPriceCatalog;
import com.carelink.inpatient.application.allergy.AllergyCrossCheck;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 问题组 A 单测：过敏 β-内酰胺交叉、批量草稿动词前缀去重与零价重复确认门禁。 */
class FullFixGroupAUnitTest {

    @Test
    @DisplayName("青霉素过敏与阿莫西林/头孢曲松交叉，头孢过敏与阿莫西林交叉，无关药不冲突")
    void betaLactamCross() {
        assertThat(AllergyCrossCheck.check("阿莫西林胶囊 0.25g", "青霉素"))
                .isEqualTo(AllergyCrossCheck.Kind.BETA_LACTAM_CROSS);
        assertThat(AllergyCrossCheck.check("注射用头孢曲松钠 2g", "青霉素"))
                .isEqualTo(AllergyCrossCheck.Kind.BETA_LACTAM_CROSS);
        assertThat(AllergyCrossCheck.check("阿莫西林胶囊", "头孢克洛"))
                .isEqualTo(AllergyCrossCheck.Kind.BETA_LACTAM_CROSS);
        assertThat(AllergyCrossCheck.check("注射用青霉素钠", "青霉素"))
                .isEqualTo(AllergyCrossCheck.Kind.DIRECT);
        assertThat(AllergyCrossCheck.check("吸入用异丙托溴铵溶液", "青霉素"))
                .isEqualTo(AllergyCrossCheck.Kind.NONE);
        assertThat(AllergyCrossCheck.isSevere("SEVERE")).isTrue();
        assertThat(AllergyCrossCheck.isSevere("MODERATE")).isFalse();
        assertThat(AllergyCrossCheck.severityLabel("MODERATE")).isEqualTo("中度");
    }

    @Test
    @DisplayName("复查/查/做动词前缀剥离：复查尿常规解析为尿常规并匹配目录价")
    void verbPrefixStrippedAndPriced() {
        assertThat(OrderDraftTextParser.stripVerbPrefix("复查尿常规")).isEqualTo("尿常规");
        assertThat(OrderDraftTextParser.stripVerbPrefix("查血常规")).isEqualTo("血常规");
        assertThat(OrderDraftTextParser.stripVerbPrefix("做心电图")).isEqualTo("心电图");
        assertThat(OrderDraftTextParser.normalizeItemName("复查尿常规"))
                .isEqualTo(OrderDraftTextParser.normalizeItemName("尿常规"));
        OrderDraftTextParser.ParsedDraft draft = OrderDraftTextParser.parse("复查尿常规临时医嘱");
        assertThat(draft.itemName()).isEqualTo("尿常规");
        OrderItemPriceCatalog.Entry entry = OrderItemPriceCatalog.match("复查尿常规");
        assertThat(entry).isNotNull();
        assertThat(entry.itemCode()).isEqualTo("LAB-URINE");
        assertThat(entry.unitPrice()).isPositive();
    }

    @Test
    @DisplayName("批量草稿「复查尿常规」+「尿常规」含零价只合并为有价一条")
    void duplicateUrineDraftsMerged() {
        IntentAction zero = draft("act-1", Map.of(
                "itemName", "复查尿常规", "orderType", "STAT", "itemType", "EXAM",
                "unitPrice", BigDecimal.ZERO, "priceMatched", false));
        IntentAction priced = draft("act-2", Map.of(
                "itemName", "尿常规", "orderType", "STAT", "itemType", "LAB",
                "itemCode", "LAB-URINE", "unitPrice", new BigDecimal("15"),
                "unit", "项", "priceMatched", true));

        List<IntentAction> merged = DoctorIntentService.dedupeOrderDrafts(List.of(zero, priced));

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).parameters().get("itemName")).isEqualTo("尿常规");
        assertThat(new BigDecimal(String.valueOf(merged.get(0).parameters().get("unitPrice"))))
                .isEqualByComparingTo("15");
        assertThat(merged.get(0).parameters().get("itemType")).isEqualTo("LAB");
    }

    @Test
    @DisplayName("零价重复草稿不可确认；单条零价与双有价重复不在此门禁拦截")
    void zeroPricedDuplicateCannotConfirm() {
        IntentAction zero = draft("act-1", Map.of(
                "itemName", "复查尿常规", "orderType", "STAT", "itemType", "EXAM",
                "unitPrice", BigDecimal.ZERO));
        IntentAction priced = draft("act-2", Map.of(
                "itemName", "尿常规", "orderType", "STAT", "itemType", "LAB",
                "unitPrice", new BigDecimal("15")));

        assertThatThrownBy(() -> DoctorIntentService.assertNoZeroPricedDuplicateDrafts(List.of(zero, priced)))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("零价重复草稿");
        DoctorIntentService.assertNoZeroPricedDuplicateDrafts(List.of(zero));
        DoctorIntentService.assertNoZeroPricedDuplicateDrafts(List.of(priced,
                draft("act-3", Map.of("itemName", "尿常规", "orderType", "STAT",
                        "itemType", "LAB", "unitPrice", new BigDecimal("15")))));
    }

    private static IntentAction draft(String actionId, Map<String, Object> parameters) {
        return new IntentAction(actionId, "CREATE_ORDER_DRAFT", "开立医嘱", 0.86, true,
                List.of("原文片段"), new LinkedHashMap<>(parameters));
    }
}
