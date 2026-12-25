package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.ai.AiModels.IntentAction;
import com.carelink.inpatient.application.ai.DoctorIntentService;
import com.carelink.inpatient.application.ai.OrderDraftTextParser;
import com.carelink.inpatient.application.ai.OrderDraftTextParser.ParsedDraft;
import com.carelink.inpatient.application.ai.OrderItemPriceCatalog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批量医嘱重复拆分修复单测：
 * 真实模型把同一条医嘱拆成两条（含零价草稿）时按规范化名称/目录编码合并；
 * 规则解析剥离途径前缀后能匹配价格目录，途径字段仍正确填充；
 * 不同频次/剂量/途径确属两条时不误合并。
 */
class BatchOrderDraftDedupeTest {

    @Test
    @DisplayName("口服前缀：规则解析剥离途径词，项目名匹配目录价，途径仍为 PO")
    void oralPrefixStrippedAndPriced() {
        ParsedDraft draft = OrderDraftTextParser.parse("口服阿司匹林每日一次长期医嘱");
        assertThat(draft.itemName()).isEqualTo("阿司匹林");
        assertThat(draft.routeCode()).isEqualTo("PO");
        assertThat(draft.frequencyCode()).isEqualTo("QD");
        assertThat(draft.orderType()).isEqualTo("LONG");

        OrderItemPriceCatalog.Entry entry = OrderItemPriceCatalog.match(draft.itemName());
        assertThat(entry).isNotNull();
        assertThat(entry.itemCode()).isEqualTo("XY-ASP102");
        assertThat(entry.unitPrice()).isEqualByComparingTo("0.35");

        // 目录本身也兜底剥前缀：AI 整名返回「口服阿司匹林」同样带价。
        OrderItemPriceCatalog.Entry aiNamed = OrderItemPriceCatalog.match("口服阿司匹林");
        assertThat(aiNamed).isNotNull();
        assertThat(aiNamed.itemCode()).isEqualTo("XY-ASP102");
        assertThat(aiNamed.unitPrice()).isEqualByComparingTo("0.35");
    }

    @Test
    @DisplayName("静滴/静脉滴注/肌注/皮下/雾化前缀均剥离并匹配价格，途径正确")
    void routePrefixesStrippedAndPriced() {
        assertDraft("静滴头孢曲松每日一次长期医嘱", "头孢曲松", "IVGTT", "XY-CRO118");
        assertDraft("静脉滴注头孢曲松钠每日一次长期医嘱", "头孢曲松钠", "IVGTT", "XY-CRO118");
        assertDraft("肌注地塞米松临时医嘱", "地塞米松", "IM", "XY-DEX116");
        assertDraft("皮下注射低分子肝素每日一次长期医嘱", "低分子肝素", "SC", "XY-HEP105");
        assertDraft("皮下低分子肝素钙每日一次长期医嘱", "低分子肝素钙", "SC", "XY-HEP105");
        assertDraft("雾化吸入布地奈德每日两次长期医嘱", "布地奈德", "INH", "XY-BUD106");
        // 「开立」后跟途径前缀：旧解析会被尾部截断整段截没。
        assertDraft("开立口服阿司匹林临时医嘱", "阿司匹林", "PO", "XY-ASP102");
        // 途径词本身即项目名时不剥坏。
        assertThat(OrderDraftTextParser.stripRoutePrefix("雾化吸入治疗")).isEqualTo("雾化吸入治疗");
        assertThat(OrderDraftTextParser.stripRoutePrefix("输液")).isEqualTo("输液");
        assertThat(OrderItemPriceCatalog.match("雾化吸入治疗").itemCode()).isEqualTo("TREAT-NEB");
    }

    @Test
    @DisplayName("AI 返回重复条目去重：阿司匹林拆两条含零价草稿，合并为有价一条")
    void aiDuplicateDraftsMergedKeepingPriced() {
        IntentAction priced = draft("act-1", Map.of(
                "itemName", "阿司匹林肠溶片", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD",
                "itemCode", "XY-ASP102", "unitPrice", new BigDecimal("0.35"),
                "unit", "片", "priceMatched", true));
        IntentAction zeroPriced = draft("act-2", Map.of(
                "itemName", "口服阿司匹林", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD",
                "unitPrice", BigDecimal.ZERO, "priceMatched", false));

        List<IntentAction> merged = DoctorIntentService.dedupeOrderDrafts(List.of(priced, zeroPriced));

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).parameters().get("itemName")).isEqualTo("阿司匹林肠溶片");
        assertThat(new BigDecimal(String.valueOf(merged.get(0).parameters().get("unitPrice"))))
                .isEqualByComparingTo("0.35");
        assertThat(merged.get(0).parameters().get("priceMatched")).isEqualTo(true);
        assertThat(merged.get(0).parameters().get("frequencyCode")).isEqualTo("QD");
        assertThat(merged.get(0).parameters().get("routeCode")).isEqualTo("PO");
    }

    @Test
    @DisplayName("规则草稿与 AI 草稿命名不一致也合并，长期口径与疗程补齐")
    void ruleAndAiDraftsMergedWithCompletion() {
        // 规则解析「口服阿司匹林每日一次」：临时口径、无疗程；AI：长期、疗程 5 天。
        IntentAction rule = draft("act-1", Map.of(
                "itemName", "阿司匹林", "orderType", "STAT", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD"));
        IntentAction ai = draft("act-2", Map.of(
                "itemName", "阿司匹林肠溶片", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD", "durationDays", 5));

        List<IntentAction> merged = DoctorIntentService.dedupeOrderDrafts(List.of(rule, ai));

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).parameters().get("orderType")).isEqualTo("LONG");
        assertThat(merged.get(0).parameters().get("durationDays")).isEqualTo(5);
        assertThat(new BigDecimal(String.valueOf(merged.get(0).parameters().get("unitPrice"))))
                .isEqualByComparingTo("0.35");
        assertThat(merged.get(0).label()).contains("长期").contains("阿司匹林");
    }

    @Test
    @DisplayName("一方缺频次时合并补齐；同名同频次完全重复只留一条")
    void missingFrequencyFilledFromDuplicate() {
        IntentAction noFrequency = draft("act-1", Map.of(
                "itemName", "口服阿司匹林", "orderType", "LONG", "itemType", "DRUG"));
        IntentAction withFrequency = draft("act-2", Map.of(
                "itemName", "阿司匹林", "orderType", "LONG", "itemType", "DRUG",
                "frequencyCode", "QD", "durationDays", 7));

        List<IntentAction> merged =
                DoctorIntentService.dedupeOrderDrafts(List.of(noFrequency, withFrequency));

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).parameters().get("itemName")).isEqualTo("阿司匹林");
        assertThat(merged.get(0).parameters().get("frequencyCode")).isEqualTo("QD");
        assertThat(merged.get(0).parameters().get("durationDays")).isEqualTo(7);
        assertThat(merged.get(0).parameters().get("routeCode")).isEqualTo("PO");
    }

    @Test
    @DisplayName("不同频次/剂量/途径确属两条，不误合并")
    void differentFrequencyDosageOrRouteKeptSeparate() {
        IntentAction qd = draft("act-1", Map.of(
                "itemName", "阿司匹林", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD"));
        IntentAction bid = draft("act-2", Map.of(
                "itemName", "阿司匹林肠溶片", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "BID"));
        assertThat(DoctorIntentService.dedupeOrderDrafts(List.of(qd, bid))).hasSize(2);

        IntentAction dose100 = draft("act-3", Map.of(
                "itemName", "阿司匹林100mg", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD"));
        IntentAction dose50 = draft("act-4", Map.of(
                "itemName", "阿司匹林50mg", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD"));
        assertThat(DoctorIntentService.dedupeOrderDrafts(List.of(dose100, dose50))).hasSize(2);

        IntentAction ivp = draft("act-5", Map.of(
                "itemName", "地塞米松", "orderType", "STAT", "itemType", "DRUG",
                "routeCode", "IVP", "frequencyCode", "QD"));
        IntentAction im = draft("act-6", Map.of(
                "itemName", "地塞米松", "orderType", "STAT", "itemType", "DRUG",
                "routeCode", "IM", "frequencyCode", "QD"));
        assertThat(DoctorIntentService.dedupeOrderDrafts(List.of(ivp, im))).hasSize(2);
    }

    @Test
    @DisplayName("不同项目与非医嘱动作不合并、顺序不变")
    void differentItemsAndNonOrderActionsKept() {
        IntentAction aspirin = draft("act-1", Map.of(
                "itemName", "口服阿司匹林", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD"));
        IntentAction omeprazole = draft("act-2", Map.of(
                "itemName", "口服奥美拉唑", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "PO", "frequencyCode", "QD"));
        IntentAction query = new IntentAction("act-3", "QUERY", "查询", 0.86, false,
                List.of("查询"), Map.of("query", "查询"));

        List<IntentAction> merged =
                DoctorIntentService.dedupeOrderDrafts(List.of(aspirin, omeprazole, query));

        assertThat(merged).hasSize(3);
        assertThat(merged.get(0).parameters().get("itemName")).isEqualTo("阿司匹林");
        assertThat(merged.get(1).parameters().get("itemName")).isEqualTo("奥美拉唑");
        assertThat(new BigDecimal(String.valueOf(merged.get(1).parameters().get("unitPrice"))))
                .isEqualByComparingTo("1.8");
        assertThat(merged.get(2).type()).isEqualTo("QUERY");
    }

    @Test
    @DisplayName("生理盐水输液 Q8H 重复两条合并：含别名命名匹配目录，与氯化钠注射液判同")
    void salineInfusionDuplicatesMerged() {
        // 目录匹配：关键词含别名（生理盐水输液含生理盐水）也要命中带价。
        OrderItemPriceCatalog.Entry entry = OrderItemPriceCatalog.match("生理盐水输液");
        assertThat(entry).isNotNull();
        assertThat(entry.itemCode()).isEqualTo("XY-NS109");
        assertThat(entry.unitPrice()).isEqualByComparingTo("4.5");
        // 长项目不被短别名抢走：心电监护仍是监护而非心电图。
        assertThat(OrderItemPriceCatalog.match("心电监护").itemCode()).isEqualTo("TREAT-MON");
        assertThat(OrderItemPriceCatalog.match("心电监护仪").itemCode()).isEqualTo("TREAT-MON");

        IntentAction salineInfusion = draft("act-1", Map.of(
                "itemName", "生理盐水输液", "orderType", "LONG", "itemType", "TREATMENT",
                "routeCode", "IVGTT", "frequencyCode", "Q8H", "durationDays", 5));
        IntentAction sodiumChloride = draft("act-2", Map.of(
                "itemName", "0.9%氯化钠注射液", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "IVGTT", "frequencyCode", "Q8H"));

        List<IntentAction> merged =
                DoctorIntentService.dedupeOrderDrafts(List.of(salineInfusion, sodiumChloride));

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).parameters().get("itemCode")).isEqualTo("XY-NS109");
        assertThat(merged.get(0).parameters().get("frequencyCode")).isEqualTo("Q8H");
        assertThat(merged.get(0).parameters().get("routeCode")).isEqualTo("IVGTT");
        assertThat(new BigDecimal(String.valueOf(merged.get(0).parameters().get("unitPrice"))))
                .isEqualByComparingTo("4.5");

        // 同名同频次完全重复（生理盐水 Q8H 两条）同样只留一条；
        // 不同频次确属两条不误合并。
        IntentAction first = draft("act-3", Map.of(
                "itemName", "生理盐水", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "IVGTT", "frequencyCode", "Q8H"));
        IntentAction second = draft("act-4", Map.of(
                "itemName", "生理盐水输液", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "IVGTT", "frequencyCode", "Q8H"));
        assertThat(DoctorIntentService.dedupeOrderDrafts(List.of(first, second))).hasSize(1);

        IntentAction q12h = draft("act-5", Map.of(
                "itemName", "生理盐水", "orderType", "LONG", "itemType", "DRUG",
                "routeCode", "IVGTT", "frequencyCode", "Q12H"));
        assertThat(DoctorIntentService.dedupeOrderDrafts(List.of(first, q12h))).hasSize(2);
    }

    private static void assertDraft(String segment, String itemName, String routeCode, String itemCode) {
        ParsedDraft draft = OrderDraftTextParser.parse(segment);
        assertThat(draft.itemName()).as(segment).isEqualTo(itemName);
        assertThat(draft.routeCode()).as(segment).isEqualTo(routeCode);
        OrderItemPriceCatalog.Entry entry = OrderItemPriceCatalog.match(draft.itemName());
        assertThat(entry).as(segment).isNotNull();
        assertThat(entry.itemCode()).as(segment).isEqualTo(itemCode);
        assertThat(entry.unitPrice()).as(segment).isPositive();
    }

    private static IntentAction draft(String actionId, Map<String, Object> parameters) {
        return new IntentAction(actionId, "CREATE_ORDER_DRAFT", "开立医嘱", 0.86, true,
                List.of("原文片段"), new LinkedHashMap<>(parameters));
    }
}
