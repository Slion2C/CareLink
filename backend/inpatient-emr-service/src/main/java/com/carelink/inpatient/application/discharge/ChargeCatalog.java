package com.carelink.inpatient.application.discharge;

import java.util.Locale;

/**
 * 费用目录（Phase 3 / issue #22）：把费用来源归入统一分类，并给出默认医保可报销标记。
 *
 * <p>分类依据优先级：医嘱 {@code itemType}（最具体）&gt; {@code sourceType}
 * （BED_DAILY/CARE_DAILY/PROCEDURE/EXECUTION 等确定性来源）&gt; {@code itemCode} 前缀
 * （存量 ORDER_ITEM 行没有保存 itemType，只能靠编码前缀，如 LAB-/EXAM-）&gt; OTHER。</p>
 *
 * <p>价格来源（前端不传价，保持现状）：</p>
 * <ul>
 *   <li>BED_DAILY：房型 {@code room_type.daily_fee} 种子价；</li>
 *   <li>CARE_DAILY：护理等级 {@code care_level.daily_fee} 种子价；</li>
 *   <li>ORDER_ITEM：医嘱明细 {@code order_item.unit_price} 开嘱时快照；</li>
 *   <li>其余来源：费用行已记账的 {@code amount}（调整时由服务端校验单价×数量）。</li>
 * </ul>
 *
 * <p>默认可报销判断：BED/CARE/EXAM/LAB/TREATMENT/DRUG 为医保目录内常规项目，默认可报销；
 * PROCEDURE（处置）与 NURSING_SERVICE（护理服务）分别与治疗、护理同类，默认可报销；
 * CONSULT（会诊）无明确医保目录依据、OTHER（未归类）无法确认目录归属，保守默认不可报销
 * （全额自付），待目录确认后再调整本类映射。</p>
 */
public final class ChargeCatalog {

    public enum Category {
        BED("床位", true),
        CARE("护理", true),
        EXAM("检查", true),
        LAB("检验", true),
        PROCEDURE("处置", true),
        TREATMENT("治疗", true),
        DRUG("药品", true),
        NURSING_SERVICE("护理服务", true),
        CONSULT("会诊", false),
        OTHER("其他", false);

        private final String label;
        private final boolean reimbursableByDefault;

        Category(String label, boolean reimbursableByDefault) {
            this.label = label;
            this.reimbursableByDefault = reimbursableByDefault;
        }

        public String label() {
            return label;
        }

        public boolean reimbursableByDefault() {
            return reimbursableByDefault;
        }
    }

    /** 价格来源标识，仅作目录说明与审计线索，不参与金额计算。 */
    public static final String PRICE_ROOM_TYPE_DAILY_FEE = "ROOM_TYPE_DAILY_FEE";
    public static final String PRICE_CARE_LEVEL_DAILY_FEE = "CARE_LEVEL_DAILY_FEE";
    public static final String PRICE_ORDER_ITEM_SNAPSHOT = "ORDER_ITEM_UNIT_PRICE_SNAPSHOT";
    public static final String PRICE_RECORDED_AMOUNT = "RECORDED_CHARGE_AMOUNT";

    /**
     * @param category     目录分类
     * @param reimbursable 默认可报销标记（取分类默认值）
     * @param priceSource  价格来源标识
     */
    public record Entry(Category category, boolean reimbursable, String priceSource) {
    }

    private ChargeCatalog() {
    }

    public static Entry classify(String sourceType, String itemCode, String orderItemType) {
        Category category = byOrderItemType(orderItemType);
        if (category == null) {
            category = bySourceType(sourceType);
        }
        if (category == null) {
            category = byItemCode(itemCode);
        }
        if (category == null) {
            category = Category.OTHER;
        }
        return new Entry(category, category.reimbursableByDefault(), priceSource(sourceType));
    }

    /** 已落库分类编码解析；未知/为空返回 null，由调用方按来源重新分类。 */
    public static Category fromCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        try {
            return Category.valueOf(code.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static String labelOf(String categoryCode) {
        Category category = fromCode(categoryCode);
        return category == null ? Category.OTHER.label() : category.label();
    }

    private static Category byOrderItemType(String itemType) {
        if (itemType == null || itemType.isBlank()) {
            return null;
        }
        return switch (itemType.trim().toUpperCase(Locale.ROOT)) {
            case "DRUG" -> Category.DRUG;
            case "LAB" -> Category.LAB;
            case "EXAM" -> Category.EXAM;
            case "TREATMENT" -> Category.TREATMENT;
            case "PROCEDURE" -> Category.PROCEDURE;
            // 医嘱 NURSING 是单项护理服务，与按日 CARE（护理等级日费）区分。
            case "NURSING" -> Category.NURSING_SERVICE;
            case "BED" -> Category.BED;
            case "CARE" -> Category.CARE;
            case "CONSULT" -> Category.CONSULT;
            default -> null;
        };
    }

    private static Category bySourceType(String sourceType) {
        if (sourceType == null || sourceType.isBlank()) {
            return null;
        }
        return switch (sourceType.trim().toUpperCase(Locale.ROOT)) {
            case DischargeRules.BED_DAILY -> Category.BED;
            case DischargeRules.CARE_DAILY -> Category.CARE;
            case "NURSING_SERVICE" -> Category.NURSING_SERVICE;
            case "PROCEDURE" -> Category.PROCEDURE;
            // EXECUTION 为医嘱执行产生的处置类费用，与 PROCEDURE 同类。
            case "EXECUTION" -> Category.PROCEDURE;
            // ORDER_ITEM / OTHER 需再看 itemCode 前缀，不在此定类。
            default -> null;
        };
    }

    private static Category byItemCode(String itemCode) {
        if (itemCode == null || itemCode.isBlank()) {
            return null;
        }
        String code = itemCode.trim().toUpperCase(Locale.ROOT);
        if (code.startsWith("BED")) {
            return Category.BED;
        }
        if (code.startsWith("CARE")) {
            return Category.CARE;
        }
        if (code.startsWith("EXAM")) {
            return Category.EXAM;
        }
        if (code.startsWith("LAB")) {
            return Category.LAB;
        }
        if (code.startsWith("DRUG")) {
            return Category.DRUG;
        }
        if (code.startsWith("CONSULT")) {
            return Category.CONSULT;
        }
        if (code.startsWith("NURSING")) {
            return Category.NURSING_SERVICE;
        }
        if (code.startsWith("PROCEDURE")) {
            return Category.PROCEDURE;
        }
        if (code.startsWith("TREATMENT")) {
            return Category.TREATMENT;
        }
        return null;
    }

    private static String priceSource(String sourceType) {
        if (sourceType == null) {
            return PRICE_RECORDED_AMOUNT;
        }
        return switch (sourceType.trim().toUpperCase(Locale.ROOT)) {
            case DischargeRules.BED_DAILY -> PRICE_ROOM_TYPE_DAILY_FEE;
            case DischargeRules.CARE_DAILY -> PRICE_CARE_LEVEL_DAILY_FEE;
            case "ORDER_ITEM" -> PRICE_ORDER_ITEM_SNAPSHOT;
            default -> PRICE_RECORDED_AMOUNT;
        };
    }
}
