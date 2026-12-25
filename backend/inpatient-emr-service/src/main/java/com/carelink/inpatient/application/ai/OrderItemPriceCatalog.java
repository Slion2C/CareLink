package com.carelink.inpatient.application.ai;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

/**
 * 医嘱项目价格目录（后端镜像）：与前端 orderItemCatalog 同源种子，
 * 供一段话批量草稿按名称回填单价/单位/编码，校对计费不再全 ¥0。
 * 匹配不到返回 null，草稿保留 0 并由前端提示手动填价。
 */
public final class OrderItemPriceCatalog {

    public record Entry(String itemCode, String itemName, List<String> aliases,
                        String itemType, String routeCode, String unit, BigDecimal unitPrice) {
    }

    private static final List<Entry> ENTRIES = List.of(
            new Entry("XY-TB101", "注射用头孢呋辛钠", List.of("头孢呋辛", "头孢呋辛钠"), "DRUG", "IVGTT", "支", new BigDecimal("18.5")),
            new Entry("XY-ASP102", "阿司匹林肠溶片", List.of("阿司匹林", "拜阿司匹灵", "肠溶阿司匹林"), "DRUG", "PO", "片", new BigDecimal("0.35")),
            new Entry("XY-OME103", "奥美拉唑肠溶胶囊", List.of("奥美拉唑", "洛赛克"), "DRUG", "PO", "粒", new BigDecimal("1.8")),
            new Entry("XY-MET104", "盐酸二甲双胍片", List.of("二甲双胍", "格华止"), "DRUG", "PO", "片", new BigDecimal("0.42")),
            new Entry("XY-HEP105", "低分子肝素钙注射液", List.of("低分子肝素", "低分子肝素钙"), "DRUG", "SC", "支", new BigDecimal("32")),
            new Entry("XY-BUD106", "吸入用布地奈德混悬液", List.of("布地奈德", "普米克令舒", "布地奈德混悬液"), "DRUG", "INH", "支", new BigDecimal("15")),
            new Entry("XY-PIP107", "注射用哌拉西林钠他唑巴坦钠", List.of("哌拉西林他唑巴坦", "哌拉西林", "特治星"), "DRUG", "IVGTT", "支", new BigDecimal("48")),
            new Entry("XY-LEV108", "左氧氟沙星氯化钠注射液", List.of("左氧氟沙星", "可乐必妥"), "DRUG", "IVGTT", "瓶", new BigDecimal("36")),
            new Entry("XY-NS109", "0.9%氯化钠注射液", List.of("生理盐水", "0.9%氯化钠注射液"), "DRUG", "IVGTT", "瓶", new BigDecimal("4.5")),
            new Entry("XY-GS110", "5%葡萄糖注射液", List.of("葡萄糖注射液", "GS", "5%葡萄糖注射液"), "DRUG", "IVGTT", "瓶", new BigDecimal("5.2")),
            new Entry("XY-AMO111", "阿莫西林胶囊", List.of("阿莫西林", "羟氨苄青霉素"), "DRUG", "PO", "粒", new BigDecimal("0.6")),
            new Entry("XY-IBU112", "布洛芬缓释胶囊", List.of("布洛芬", "芬必得"), "DRUG", "PO", "粒", new BigDecimal("0.8")),
            new Entry("XY-NIF113", "硝苯地平控释片", List.of("硝苯地平", "拜新同"), "DRUG", "PO", "片", new BigDecimal("1.2")),
            new Entry("XY-INS114", "门冬胰岛素注射液", List.of("门冬胰岛素", "诺和锐"), "DRUG", "SC", "支", new BigDecimal("65")),
            new Entry("XY-H115", "盐酸奥司他韦胶囊", List.of("奥司他韦", "达菲"), "DRUG", "PO", "粒", new BigDecimal("12")),
            new Entry("XY-DEX116", "地塞米松磷酸钠注射液", List.of("地塞米松", "氟美松"), "DRUG", "IVP", "支", new BigDecimal("2.5")),
            new Entry("XY-FUR117", "呋塞米注射液", List.of("呋塞米", "速尿"), "DRUG", "IVP", "支", new BigDecimal("3.2")),
            new Entry("XY-CRO118", "注射用头孢曲松钠", List.of("头孢曲松", "头孢曲松钠"), "DRUG", "IVGTT", "支", new BigDecimal("25")),
            new Entry("XY-INS119", "甘精胰岛素注射液", List.of("甘精胰岛素", "来得时"), "DRUG", "SC", "支", new BigDecimal("80")),
            new Entry("XY-CAG120", "葡萄糖酸钙注射液", List.of("葡萄糖酸钙"), "DRUG", "IVGTT", "支", new BigDecimal("6")),
            new Entry("LAB-CBC", "血常规", List.of("血象", "血细胞分析", "CBC"), "LAB", "", "项", new BigDecimal("25")),
            new Entry("LAB-URINE", "尿常规", List.of("尿液分析", "尿检"), "LAB", "", "项", new BigDecimal("15")),
            new Entry("LAB-LFT", "肝功能", List.of("肝功", "LFT"), "LAB", "", "项", new BigDecimal("60")),
            new Entry("LAB-RFT", "肾功能", List.of("肾功", "RFT"), "LAB", "", "项", new BigDecimal("50")),
            new Entry("LAB-ELEC", "电解质", List.of("电解质四项", "生化电解质"), "LAB", "", "项", new BigDecimal("40")),
            new Entry("LAB-COAG", "凝血功能", List.of("凝血四项", "凝血", "PT/APTT"), "LAB", "", "项", new BigDecimal("55")),
            new Entry("LAB-ABG", "血气分析", List.of("血气", "动脉血气"), "LAB", "", "项", new BigDecimal("70")),
            new Entry("LAB-GLU", "血糖", List.of("空腹血糖", "末梢血糖", "GLU"), "LAB", "", "项", new BigDecimal("10")),
            new Entry("EXAM-CT-CHEST", "胸部CT", List.of("胸CT", "CT胸部", "胸部 CT"), "EXAM", "", "次", new BigDecimal("260")),
            new Entry("EXAM-ECG", "心电图", List.of("ECG", "心电"), "EXAM", "", "次", new BigDecimal("45")),
            new Entry("EXAM-US-ABD", "腹部超声", List.of("腹部B超", "B超", "腹部彩超"), "EXAM", "", "次", new BigDecimal("120")),
            new Entry("EXAM-MRI-HEAD", "头颅MRI", List.of("头颅核磁", "颅脑MRI", "脑MRI"), "EXAM", "", "次", new BigDecimal("580")),
            new Entry("EXAM-XRAY-CHEST", "胸部X线", List.of("胸片", "胸部DR", "X线胸片"), "EXAM", "", "次", new BigDecimal("80")),
            new Entry("EXAM-GASTRO", "胃镜", List.of("胃镜检查", "电子胃镜"), "EXAM", "", "次", new BigDecimal("320")),
            new Entry("TREAT-O2", "低流量吸氧", List.of("吸氧", "低流量给氧"), "TREATMENT", "", "次", new BigDecimal("20")),
            new Entry("TREAT-NEB", "雾化吸入治疗", List.of("雾化吸入", "雾化治疗", "雾化"), "TREATMENT", "", "次", new BigDecimal("30")),
            new Entry("TREAT-MON", "心电监护", List.of("监护", "ECG监护"), "TREATMENT", "", "日", new BigDecimal("80")),
            new Entry("TREAT-WOUND", "伤口换药", List.of("换药", "清创换药"), "TREATMENT", "", "次", new BigDecimal("35")),
            new Entry("TREAT-CATH", "留置导尿", List.of("导尿", "留置尿管"), "TREATMENT", "", "次", new BigDecimal("50")),
            new Entry("NURS-L1", "一级护理", List.of("特级护理", "I级护理", "一级护理费"), "NURSING", "", "日", new BigDecimal("40")),
            new Entry("NURS-L2", "二级护理", List.of("II级护理", "二级护理费"), "NURSING", "", "日", new BigDecimal("30")),
            new Entry("NURS-L3", "三级护理", List.of("III级护理", "三级护理费"), "NURSING", "", "日", new BigDecimal("20")),
            new Entry("NURS-ORAL", "口腔护理", List.of("口腔清洁"), "NURSING", "", "次", new BigDecimal("15")),
            new Entry("NURS-PRESS", "压疮护理", List.of("压疮", "防压疮"), "NURSING", "", "次", new BigDecimal("25")),
            new Entry("NURS-TURN", "翻身拍背", List.of("翻身", "拍背", "叩背"), "NURSING", "", "次", new BigDecimal("15")),
            new Entry("CONSULT-CARD", "心内科会诊", List.of("心内会诊", "心血管会诊"), "CONSULT", "", "科", new BigDecimal("80")),
            new Entry("CONSULT-RESP", "呼吸内科会诊", List.of("呼吸科会诊", "呼吸会诊"), "CONSULT", "", "科", new BigDecimal("80")),
            new Entry("CONSULT-GS", "普外科会诊", List.of("外科会诊", "普外会诊"), "CONSULT", "", "科", new BigDecimal("80")),
            new Entry("CONSULT-NEURO", "神经内科会诊", List.of("神内会诊", "神经科会诊"), "CONSULT", "", "科", new BigDecimal("80")),
            new Entry("CONSULT-PHARM", "临床药师会诊", List.of("药师会诊", "药学门诊"), "CONSULT", "", "科", new BigDecimal("60"))
    );

    private OrderItemPriceCatalog() {
    }

    /**
     * 按项目名/别名/编码匹配：精确 > 前缀 > 包含；无匹配 null。
     * 原名匹配不到时剥离途径/动词前缀再试（「口服阿司匹林」「静滴头孢曲松」「复查尿常规」），
     * 避免 AI/规则草稿带途径词时回填不到价格（零价草稿）；原名优先，
     * 保证「雾化吸入治疗」这类途径词即项目名的条目不被剥坏。
     */
    public static Entry match(String itemName) {
        if (itemName == null || itemName.isBlank()) {
            return null;
        }
        Entry direct = matchKeyword(itemName.trim().toLowerCase(Locale.ROOT));
        if (direct != null) {
            return direct;
        }
        String stripped = OrderDraftTextParser.stripActionPrefixes(itemName.trim());
        return stripped.equals(itemName.trim())
                ? null
                : matchKeyword(stripped.toLowerCase(Locale.ROOT));
    }

    private static Entry matchKeyword(String keyword) {
        // 精确优先：途径词即项目名（雾化吸入治疗）/同名异类（心电监护 vs 心电图）不被包含匹配抢走。
        for (Entry entry : ENTRIES) {
            if (keyword.equals(entry.itemName().toLowerCase(Locale.ROOT))
                    || keyword.equals(entry.itemCode().toLowerCase(Locale.ROOT))
                    || entry.aliases().stream().anyMatch(a -> keyword.equals(a.toLowerCase(Locale.ROOT)))) {
                return entry;
            }
        }
        Entry prefix = null;
        Entry contains = null;
        int containsTokenLength = -1;
        for (Entry entry : ENTRIES) {
            String name = entry.itemName().toLowerCase(Locale.ROOT);
            String code = entry.itemCode().toLowerCase(Locale.ROOT);
            List<String> aliases = entry.aliases().stream().map(a -> a.toLowerCase(Locale.ROOT)).toList();
            if (prefix == null && (name.startsWith(keyword) || code.startsWith(keyword)
                    || aliases.stream().anyMatch(a -> a.startsWith(keyword)))) {
                prefix = entry;
            }
            // 包含双向：项目名含关键词（氯化钠注射液→0.9%氯化钠注射液），或关键词含
            // 名称/别名（生理盐水输液含别名生理盐水、头孢曲松钠输液含头孢曲松钠）；
            // 后者不匹配会让草稿零价且与目录名草稿判异、批量重复两条。
            // 取命中词最长者，避免短别名（心电）抢长项目（心电监护）。
            int tokenLength = -1;
            if (name.contains(keyword) || code.contains(keyword)
                    || aliases.stream().anyMatch(a -> a.contains(keyword))) {
                tokenLength = keyword.length();
            }
            for (String token : aliases) {
                if (token.length() >= 2 && keyword.contains(token)) {
                    tokenLength = Math.max(tokenLength, token.length());
                }
            }
            if (name.length() >= 2 && keyword.contains(name)) {
                tokenLength = Math.max(tokenLength, name.length());
            }
            if (tokenLength > containsTokenLength) {
                containsTokenLength = tokenLength;
                contains = entry;
            }
        }
        return prefix != null ? prefix : contains;
    }
}
