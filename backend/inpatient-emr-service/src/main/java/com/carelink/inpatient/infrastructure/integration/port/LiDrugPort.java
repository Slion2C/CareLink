package com.carelink.inpatient.infrastructure.integration.port;

import java.math.BigDecimal;
import java.util.List;

/**
 * 李组药品与用药安全防腐层，对接 /internal/li/v1 的 4 个接口：
 * LI-DRUG-01 目录、LI-DRUG-02 详情/权威定价、LI-DRUG-03 库存预检、LI-DRUG-04 相互作用检查。
 * 与既有住院域 PharmacyPort 完全隔离，零破坏。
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

    record LiDrugItem(
            String drugId,
            String drugName,
            String drugFormat,
            BigDecimal drugPrice,
            BigDecimal stockQuantity,
            String substituteGroup,
            boolean enabled
    ) {
    }

    record StockCheckItem(String drugId, BigDecimal drugNumber) {
    }

    record ShortageItem(
            String drugId,
            String drugName,
            BigDecimal drugNumber,
            BigDecimal stockQuantity
    ) {
    }

    record StockCheckResult(boolean enough, List<ShortageItem> shortageItems) {
        public StockCheckResult {
            shortageItems = shortageItems == null ? List.of() : List.copyOf(shortageItems);
        }
    }

    record InteractionCheckItem(String drugId, String drugName) {
    }

    record InteractionWarning(
            String drugId,
            String relatedDrugId,
            String severity,
            String message
    ) {
    }

    record InteractionCheckResult(
            boolean unchecked,
            boolean blocked,
            List<InteractionWarning> warnings
    ) {
        public InteractionCheckResult {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    record StockCheckRequest(List<StockCheckItem> items) {
    }

    record InteractionCheckRequest(List<InteractionCheckItem> items) {
    }
}
