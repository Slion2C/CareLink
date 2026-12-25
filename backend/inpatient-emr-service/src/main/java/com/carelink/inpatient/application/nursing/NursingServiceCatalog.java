package com.carelink.inpatient.application.nursing;

import com.carelink.inpatient.application.discharge.ChargeCatalog;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Phase 4（issue #23）按病情服务推荐的种子目录（代码内定义，暂无目录表）。
 * 价格为演示种子价（元），与 care_level.daily_fee 同口径；正式目录接入后应改为查表。
 *
 * <p>确认生成护理任务时同步按本目录价计费（问题 2 修复）：一个任务一条费用行、
 * 数量 1 个目录单位，来源 {@link #CHARGE_SOURCE_TYPE}、sourceId 为任务编号、
 * chargeKey {@link #chargeKey(long)} 唯一防重复计费；零价服务（如健康宣教）
 * 不产生费用行。任务跳过/取消/患者拒绝时按 Phase 5 口径作废该行退费
 * （见 ChargeService 的服务费用同步）。</p>
 *
 * <p>费用分类与 Phase 3 {@code ChargeCatalog} 对齐：
 * NURSING -> NURSING_SERVICE（护理服务）、TREATMENT -> TREATMENT（治疗）、
 * MONITORING -> TREATMENT（监护类暂归治疗，目录确认后再拆）、
 * EDUCATION -> OTHER（宣教无明确医保目录依据，保守归其他、默认不可报销）。</p>
 */
public final class NursingServiceCatalog {

    /** 服务推荐确认计费的费用来源类型，sourceId 为 execution_task 编号。 */
    public static final String CHARGE_SOURCE_TYPE = "NURSING_SERVICE";

    public record Entry(
            String serviceCode,
            String serviceName,
            String category,
            BigDecimal unitPrice,
            String unit,
            String suggestedFrequency,
            List<String> diagnosisKeywords
    ) {
    }

    public static final List<Entry> ENTRIES = List.of(
            new Entry("TURNING", "翻身护理", "NURSING", new BigDecimal("15.00"), "次", "每2小时1次",
                    List.of("卧床", "偏瘫", "昏迷", "骨折", "术后", "手术", "脑卒中", "脑梗", "脊髓")),
            new Entry("ORAL_CARE", "口腔护理", "NURSING", new BigDecimal("12.00"), "次", "每日2次",
                    List.of("昏迷", "意识", "禁食", "气管", "卧床", "发热")),
            new Entry("PRESSURE_ULCER_PREVENTION", "压疮预防", "NURSING", new BigDecimal("20.00"), "日", "每日评估并减压",
                    List.of("卧床", "偏瘫", "消瘦", "水肿", "昏迷", "骨折")),
            new Entry("FALL_PREVENTION", "跌倒预防", "NURSING", new BigDecimal("10.00"), "日", "每日评估",
                    List.of("头晕", "眩晕", "偏瘫", "骨折", "贫血", "低血压", "脑")),
            new Entry("PERINEAL_CARE", "会阴护理", "NURSING", new BigDecimal("15.00"), "次", "每日2次",
                    List.of("导尿", "尿路", "留置", "卧床", "昏迷")),
            new Entry("NEBULIZATION", "雾化吸入", "TREATMENT", new BigDecimal("25.00"), "次", "每日2次",
                    List.of("肺炎", "慢阻肺", "哮喘", "支气管", "咳嗽", "痰", "呼吸道感染")),
            new Entry("SPUTUM_SUCTION", "吸痰护理", "TREATMENT", new BigDecimal("30.00"), "次", "按需",
                    List.of("痰", "呼吸衰竭", "气管", "昏迷")),
            new Entry("OXYGEN_THERAPY", "吸氧", "TREATMENT", new BigDecimal("40.00"), "日", "持续低流量",
                    List.of("呼吸衰竭", "肺炎", "慢阻肺", "心衰", "低氧", "呼吸困难")),
            new Entry("ECG_MONITORING", "心电监护", "MONITORING", new BigDecimal("96.00"), "日", "持续",
                    List.of("冠心病", "心律", "心衰", "心肌梗死", "心梗", "心脏", "高血压危象")),
            new Entry("GLUCOSE_MONITORING", "血糖监测", "MONITORING", new BigDecimal("8.00"), "次", "每日4次（三餐前及睡前）",
                    List.of("糖尿病", "血糖")),
            new Entry("VITAL_SIGNS_MONITORING", "生命体征监测", "MONITORING", new BigDecimal("20.00"), "日", "每4小时1次",
                    List.of("发热", "感染", "术后", "手术", "休克", "出血")),
            new Entry("PAIN_ASSESSMENT", "疼痛评估", "MONITORING", new BigDecimal("10.00"), "次", "每日2次",
                    List.of("疼痛", "术后", "手术", "骨折", "癌")),
            new Entry("HEALTH_EDUCATION", "健康宣教", "EDUCATION", new BigDecimal("0.00"), "次", "每周1次",
                    List.of("糖尿病", "高血压", "冠心病", "慢阻肺", "哮喘")),
            new Entry("REHAB_GUIDANCE", "康复指导", "EDUCATION", new BigDecimal("30.00"), "次", "每日1次",
                    List.of("偏瘫", "骨折", "术后", "脑卒中", "脑梗", "关节"))
    );

    private static final Map<String, Entry> BY_CODE = ENTRIES.stream()
            .collect(Collectors.toUnmodifiableMap(Entry::serviceCode, Function.identity()));

    private NursingServiceCatalog() {
    }

    public static Entry byCode(String serviceCode) {
        return serviceCode == null ? null : BY_CODE.get(serviceCode.trim());
    }

    /** 一任务一费用行的幂等键，配合 uk_charge_key 唯一约束防重复计费。 */
    public static String chargeKey(long taskId) {
        return "SVC-TASK-" + taskId;
    }

    /** 是否计费：目录价大于 0 才产生费用行，零价宣教不占结算行。 */
    public static boolean billable(BigDecimal unitPrice) {
        return unitPrice != null && unitPrice.signum() > 0;
    }

    /**
     * 服务分类到费用目录条目（分类 + 默认可报销标记），供计费时同步医保拆分。
     * 经 ChargeCatalog.classify 的医嘱 itemType 通道映射，不另设分类口径：
     * NURSING->护理服务、TREATMENT/MONITORING->治疗、其余（EDUCATION 等）->其他。
     */
    public static ChargeCatalog.Entry chargeEntry(String serviceCategory) {
        String orderItemType = switch (serviceCategory == null ? "" : serviceCategory.trim()) {
            case "NURSING" -> "NURSING";
            case "TREATMENT", "MONITORING" -> "TREATMENT";
            default -> null;
        };
        return ChargeCatalog.classify(CHARGE_SOURCE_TYPE, null, orderItemType);
    }
}
