package com.carelink.inpatient.infrastructure.integration.port;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 李组药品与用药安全防腐层，对接 /internal/li/v1 的 4 个接口：
 * LI-DRUG-01 目录、LI-DRUG-02 详情/权威定价、LI-DRUG-03 库存预检、LI-DRUG-04 相互作用检查。
 * 与既有住院域 PharmacyPort 完全隔离，零破坏。
 *
 * <p>宽容解析原则（沈组侧适配，李组零改动）：07 文档未定义的字段缺失时不崩、不误判——
 * {@code enabled} 缺失按启用、相互作用 {@code blocked/unchecked} 缺失按安全侧推导（见各记录注释）。
 * 未知字段一律忽略，李组新增字段不影响沈组反序列化。</p>
 */
public interface LiDrugPort {

    List<LiDrugItem> listDrugs(String keyword);

    LiDrugItem getDrug(String drugId);

    /**
     * LI-DRUG-03：只校验，绝不预扣或锁定库存。
     */
    StockCheckResult checkStock(List<StockCheckItem> items);

    /**
     * LI-DRUG-04：知识不足必须返回 unchecked=true，严禁冒充无相互作用。
     */
    InteractionCheckResult checkInteractions(List<InteractionCheckItem> items);

    /**
     * LI-DRUG-01/02 药品条目。07 文档字段清单无 {@code enabled}，故改为可空 {@link Boolean}：
     * 缺失（null）按启用处理，仅明确 {@code false} 才判停用拒绝开方，避免李组按文档返回时
     * 全部药品被误判停用。判断启停请用 {@link #isEnabled()}，不要直接拆箱 {@code enabled()}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record LiDrugItem(
            String drugId,
            String drugName,
            String drugFormat,
            BigDecimal drugPrice,
            BigDecimal stockQuantity,
            String substituteGroup,
            Boolean enabled
    ) {
        /** enabled 缺失按启用；仅明确 false 为停用。 */
        public boolean isEnabled() {
            return !Boolean.FALSE.equals(enabled);
        }
    }

    record StockCheckItem(String drugId, BigDecimal drugNumber) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ShortageItem(
            String drugId,
            String drugName,
            BigDecimal drugNumber,
            BigDecimal stockQuantity
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record StockCheckResult(boolean enough, List<ShortageItem> shortageItems) {
        public StockCheckResult {
            shortageItems = shortageItems == null
                    ? List.of()
                    : shortageItems.stream().filter(Objects::nonNull).toList();
        }
    }

    record InteractionCheckItem(String drugId, String drugName) {
    }

    /**
     * LI-DRUG-04 警告条目。severity 宽容规范化：缺失/空白归为 {@code UNKNOWN}（知识不足，
     * 不冒充安全），其余 trim 后大写透传，未知 severity 不崩、原样保留供前端展示。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record InteractionWarning(
            String drugId,
            String relatedDrugId,
            String severity,
            String message
    ) {
        public InteractionWarning {
            severity = severity == null || severity.isBlank()
                    ? "UNKNOWN"
                    : severity.trim().toUpperCase(Locale.ROOT);
        }

        /** 是否属阻断级严重程度（禁忌联用）：HIGH 及等价写法。 */
        public boolean isBlockingSeverity() {
            return "HIGH".equals(severity)
                    || "CRITICAL".equals(severity)
                    || "CONTRAINDICATED".equals(severity);
        }
    }

    /**
     * LI-DRUG-04 结果。07 文档几乎未定义结构，字段缺失时按安全侧推导（沈组选择，注明于此）：
     * <ul>
     *   <li>{@code blocked} 缺失：warnings 中存在阻断级 severity（HIGH/CRITICAL/CONTRAINDICATED）
     *       即推导为阻断（blocked=true，禁止开方）；无此类警告则 false。
     *       李组明确返回 blocked 时以其为准，不覆盖。</li>
     *   <li>{@code unchecked} 缺失：默认 true，透传为处方 interactionUnchecked 标记，
     *       不冒充「已核查无相互作用」；李组明确返回时以其为准。</li>
     *   <li>{@code warnings} 缺失/含 null 行：归为空表/过滤，不崩。</li>
     * </ul>
     * 规范化后 blocked/unchecked 恒非空；调用方仍建议用 {@link #isBlocked()}/{@link #isUnchecked()}。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record InteractionCheckResult(
            Boolean unchecked,
            Boolean blocked,
            List<InteractionWarning> warnings
    ) {
        public InteractionCheckResult {
            warnings = warnings == null
                    ? List.of()
                    : warnings.stream().filter(Objects::nonNull).toList();
            if (blocked == null) {
                blocked = warnings.stream().anyMatch(InteractionWarning::isBlockingSeverity);
            }
            if (unchecked == null) {
                unchecked = Boolean.TRUE;
            }
        }

        public boolean isBlocked() {
            return Boolean.TRUE.equals(blocked);
        }

        public boolean isUnchecked() {
            return Boolean.TRUE.equals(unchecked);
        }
    }

    record StockCheckRequest(List<StockCheckItem> items) {
    }

    record InteractionCheckRequest(List<InteractionCheckItem> items) {
    }
}
