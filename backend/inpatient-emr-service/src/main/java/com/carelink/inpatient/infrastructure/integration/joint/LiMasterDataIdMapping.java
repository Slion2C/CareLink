package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.util.Map;
import java.util.Optional;

/**
 * 沈组 ↔ 李组主数据 ID 映射（药品 / 检查项目），仅 joint 出站适配层使用。
 *
 * <p>来源：2026-12-28 李组目录核对结果。李组目录共 3 药 3 检查，joint 目录
 * 只展示李组有的项目，按李组目录 ID 下单：
 * 药品阿莫西林沈组 5 → 李组 5、头孢克肟沈组 10 → 李组 6、布洛芬沈组 6 → 李组 7；
 * 检查血常规沈组 21 → 李组 21、胸部CT平扫沈组 35 → 李组 35、
 * 腹部超声沈组 39 → 李组 36（李组当前不可开单，目录展示保留不可开状态）。
 * 头孢克肟/腹部超声沈组本地无同号主数据（沈组 6 是布洛芬、36 是心电图），
 * 故新编沈组 ID 10/39 映射，绝不把沈组 ID 直接发给李组（防串药 / 串检查：
 * 如沈组 7 是华法林、李组 7 是布洛芬，同号异物）。
 * 沈组其余药品（7 华法林钠片 / 8 阿司匹林肠溶片 / 9 奥司他韦胶囊）与检查
 * （36 心电图 / 37 核磁共振 / 38 骨密度测定）在李组目录无对应，
 * joint 目录过滤不展示，下单时在沈组侧拦截。</p>
 *
 * <p>ID 口径约定：{@code LiDrugPort} / {@code LiExamPort} 边界恒为沈组 ID
 * （沈组落单、前端选择、快捷开单均用沈组 ID）；出站发往李组前经本表翻译为李组 ID，
 * 李组响应（目录 / 详情 / 缺货 / 相互作用警告）中的李组 ID 经本表反查回沈组 ID。
 * 李组目录中尚无沈组对应的条目（药品/检查）在 joint 目录响应里直接过滤，
 * 只展示已映射项目；下单入参按沈组 ID 解释，未映射者一律拦截。
 * 入站执行回调只携带沈组检查分项 ID（examRequestId），不带目录 ID，无需反查。</p>
 *
 * <p>local-stub 模式不经过本表，行为不变。后续李组目录扩充对应关系时，
 * 只改本表并补契约测试，不要在各适配器里散写 ID。</p>
 */
final class LiMasterDataIdMapping {

    /** 沈组药品 ID → 李组药品 ID（2026-12-28 李组目录核对）。 */
    private static final Map<String, String> DRUG_SHEN_TO_LI = Map.of(
            "5", "5",   // 阿莫西林胶囊
            "10", "6",  // 头孢克肟胶囊（沈组新编 10，李组 6）
            "6", "7"    // 布洛芬缓释胶囊
    );

    /** 沈组检查项目 ID → 李组检查项目 ID（2026-12-28 李组目录核对）。 */
    private static final Map<String, String> EXAM_SHEN_TO_LI = Map.of(
            "21", "21", // 血常规
            "35", "35", // 胸部CT平扫
            "39", "36"  // 腹部超声（沈组新编 39，李组 36，当前不可开单）
    );

    /** 李组药品 ID → 沈组药品 ID（反查）。 */
    private static final Map<String, String> DRUG_LI_TO_SHEN = invert(DRUG_SHEN_TO_LI);

    /** 李组检查项目 ID → 沈组检查项目 ID（反查）。 */
    private static final Map<String, String> EXAM_LI_TO_SHEN = invert(EXAM_SHEN_TO_LI);

    /** 沈组已知无李组对应药品（拦截提示带药名，医生一眼知道改选什么）。 */
    private static final Map<String, String> UNMAPPED_SHEN_DRUGS = Map.of(
            "7", "华法林钠片",
            "8", "阿司匹林肠溶片",
            "9", "奥司他韦胶囊"
    );

    /** 沈组已知无李组对应检查项目（拦截提示带项目名）。 */
    private static final Map<String, String> UNMAPPED_SHEN_EXAMS = Map.of(
            "36", "心电图",
            "37", "核磁共振",
            "38", "骨密度测定"
    );

    private LiMasterDataIdMapping() {
    }

    /**
     * 沈组药品 ID → 李组药品 ID。无对应时抛状态冲突拦截下单，
     * 不发出站请求。入参须已做非空校验。
     */
    static String drugToLi(String shenDrugId) {
        String liId = DRUG_SHEN_TO_LI.get(normalize(shenDrugId));
        if (liId == null) {
            String name = UNMAPPED_SHEN_DRUGS.get(normalize(shenDrugId));
            throw new DomainExceptions.StateConflictException(name != null
                    ? "「" + name + "」在李组药品目录中无对应药品，joint 联调模式暂不可开立，"
                            + "请改选已联调药品（阿莫西林胶囊、头孢克肟胶囊、布洛芬缓释胶囊）"
                    : "所选药品尚未与李组药品目录建立对应关系，joint 联调模式暂不可开立，"
                            + "请改选已联调药品（阿莫西林胶囊、头孢克肟胶囊、布洛芬缓释胶囊）");
        }
        return liId;
    }

    /**
     * 沈组检查项目 ID → 李组检查项目 ID。无对应时抛状态冲突拦截下单，
     * 不发出站请求。入参须已做非空校验。
     */
    static String examToLi(String shenMedicalTechnologyId) {
        String liId = EXAM_SHEN_TO_LI.get(normalize(shenMedicalTechnologyId));
        if (liId == null) {
            String name = UNMAPPED_SHEN_EXAMS.get(normalize(shenMedicalTechnologyId));
            throw new DomainExceptions.StateConflictException(name != null
                    ? "「" + name + "」在李组检查目录中无对应项目，joint 联调模式暂不可开立，"
                            + "请改选已联调项目（血常规、胸部CT平扫）"
                    : "所选检查项目尚未与李组检查目录建立对应关系，joint 联调模式暂不可开立，"
                            + "请改选已联调项目（血常规、胸部CT平扫）");
        }
        return liId;
    }

    /** 李组药品 ID 反查沈组药品 ID；无对应（李组目录独有条目）返回空。 */
    static Optional<String> drugToShen(String liDrugId) {
        return Optional.ofNullable(DRUG_LI_TO_SHEN.get(normalize(liDrugId)));
    }

    /** 李组检查项目 ID 反查沈组检查项目 ID；无对应（李组目录独有条目）返回空。 */
    static Optional<String> examToShen(String liMedicalTechnologyId) {
        return Optional.ofNullable(EXAM_LI_TO_SHEN.get(normalize(liMedicalTechnologyId)));
    }

    private static Map<String, String> invert(Map<String, String> source) {
        java.util.Map<String, String> inverted = new java.util.HashMap<>();
        source.forEach((shen, li) -> inverted.put(li, shen));
        return Map.copyOf(inverted);
    }

    /** ID 规范化：去空白；纯数字去前导零（"06" 与 "6" 同一主数据）。null 归空串。 */
    private static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (!trimmed.isEmpty() && trimmed.chars().allMatch(Character::isDigit)) {
            int firstNonZero = 0;
            while (firstNonZero < trimmed.length() - 1 && trimmed.charAt(firstNonZero) == '0') {
                firstNonZero++;
            }
            return trimmed.substring(firstNonZero);
        }
        return trimmed;
    }
}
