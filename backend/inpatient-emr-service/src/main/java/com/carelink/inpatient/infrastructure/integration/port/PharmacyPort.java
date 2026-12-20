package com.carelink.inpatient.infrastructure.integration.port;

import java.util.List;

/**
 * 药品知识防腐层。李组处方接口未冻结前，结果必须带 sourceLabel，verified=false 表示尚未完成真实校验。
 */
public interface PharmacyPort {

    DrugInfo getDrug(String drugId);

    InteractionCheckResult checkInteractions(List<DrugCheckItem> items);

    record DrugCheckItem(String drugId, String drugName) {
    }

    record DrugInfo(String drugId, String drugName, String sourceLabel, boolean verified) {
    }

    record InteractionFinding(String drugId, String message, String severity) {
    }

    record InteractionCheckResult(String sourceLabel, boolean verified, List<InteractionFinding> findings) {
        public InteractionCheckResult {
            findings = findings == null ? List.of() : List.copyOf(findings);
        }
    }
}
