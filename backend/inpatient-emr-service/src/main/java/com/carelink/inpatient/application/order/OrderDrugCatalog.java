package com.carelink.inpatient.application.order;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 服务端药品目录派生（D-03）：高危 / 需皮试标记只由服务端目录决定，
 * 客户端自报的 highRisk / skinTestRequired 只能加严不能降级
 * （传 false 不能绕过目录标记；传 true 的额外谨慎由调用方保留）。目录编码与前端 orderItemCatalog 对齐；
 * 目录外药品按药名关键词保守派生（β-内酰胺类需皮试、高警示药品高危）。
 */
public final class OrderDrugCatalog {

    public record Derived(boolean highRisk, boolean skinTestRequired) {
    }

    private static final Derived NONE = new Derived(false, false);

    /** 目录编码 -> (高危, 需皮试)，与前端 ORDER_ITEM_CATALOG 同源。 */
    private static final Map<String, Derived> BY_CODE = Map.ofEntries(
            Map.entry("XY-TB101", new Derived(false, true)),   // 注射用头孢呋辛钠
            Map.entry("XY-ASP102", NONE),                      // 阿司匹林
            Map.entry("XY-OME103", NONE),                      // 奥美拉唑
            Map.entry("XY-MET104", NONE),                      // 二甲双胍
            Map.entry("XY-HEP105", new Derived(true, false)),  // 低分子肝素钙
            Map.entry("XY-BUD106", NONE),                      // 布地奈德
            Map.entry("XY-PIP107", new Derived(false, true)),  // 哌拉西林他唑巴坦
            Map.entry("XY-LEV108", NONE),                      // 左氧氟沙星
            Map.entry("XY-NS109", NONE),                       // 氯化钠注射液
            Map.entry("XY-GS110", NONE),                       // 葡萄糖注射液
            Map.entry("XY-AMO111", new Derived(false, true)),  // 阿莫西林
            Map.entry("XY-IBU112", NONE),                      // 布洛芬
            Map.entry("XY-NIF113", NONE),                      // 硝苯地平
            Map.entry("XY-INS114", new Derived(true, false)),  // 门冬胰岛素
            Map.entry("XY-H115", NONE),                        // 奥司他韦
            Map.entry("XY-DEX116", NONE),                      // 地塞米松
            Map.entry("XY-FUR117", NONE),                      // 呋塞米
            Map.entry("XY-CRO118", new Derived(false, true)),  // 头孢曲松
            Map.entry("XY-INS119", new Derived(true, false)),  // 甘精胰岛素
            Map.entry("XY-CAG120", NONE)                       // 葡萄糖酸钙
    );

    /** 需皮试的 β-内酰胺类药名关键词（目录外药品保守派生）。 */
    private static final List<String> SKIN_TEST_KEYWORDS = List.of(
            "青霉素", "头孢", "阿莫西林", "氨苄西林", "哌拉西林", "苯唑西林",
            "氯唑西林", "双氯西林", "萘夫西林", "替卡西林", "美洛西林", "阿洛西林",
            "美罗培南", "亚胺培南", "厄他培南", "多尼培南", "比阿培南",
            "penicillin", "amoxicillin", "ampicillin", "piperacillin",
            "cephalosporin", "cefazolin", "cefuroxime", "ceftriaxone",
            "cefotaxime", "ceftazidime", "cefepime", "cefaclor", "cefixime",
            "meropenem", "imipenem", "ertapenem");

    /** 高警示药品药名关键词（目录外药品保守派生）。 */
    private static final List<String> HIGH_RISK_KEYWORDS = List.of(
            "胰岛素", "肝素", "华法林", "氯化钾", "地高辛", "甲氨蝶呤",
            "肾上腺素", "去甲肾上腺素", "多巴胺", "硝普钠", "胺碘酮",
            "insulin", "heparin", "warfarin", "digoxin", "methotrexate",
            "epinephrine", "norepinephrine", "dopamine", "amiodarone");

    private OrderDrugCatalog() {
    }

    public static Derived derive(String itemType, String itemCode, String itemName) {
        if (!"DRUG".equals(itemType)) {
            return NONE;
        }
        if (itemCode != null) {
            Derived byCode = BY_CODE.get(itemCode.trim().toUpperCase(Locale.ROOT));
            if (byCode != null) {
                return byCode;
            }
        }
        String name = itemName == null ? "" : itemName.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) {
            return NONE;
        }
        return new Derived(
                containsAny(name, HIGH_RISK_KEYWORDS),
                containsAny(name, SKIN_TEST_KEYWORDS));
    }

    private static boolean containsAny(String text, List<String> keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
