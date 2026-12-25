package com.carelink.inpatient.application.safety;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 模块 L 危急值闭环与 SBAR 交接班接口对象，对齐 06 住院接口对象。
 */
public final class ClinicalSafetyModels {

    private ClinicalSafetyModels() {
    }

    public record CriticalValueAckRequest(String actionNote, Long version) {
    }

    public record CriticalValueAlert(
            String alertId,
            String alertNo,
            String encounterId,
            String inpatientNo,
            String bedCode,
            String sourceType,
            String itemName,
            String valueText,
            String refRange,
            OffsetDateTime reportedAt,
            OffsetDateTime deadlineAt,
            String status,
            boolean escalated,
            String actionNote,
            String handledBy,
            OffsetDateTime handledAt,
            String linkedEmrRecordId,
            OffsetDateTime createdAt,
            Integer version
    ) {
    }

    public record HandoverItem(
            String encounterId,
            String inpatientNo,
            String patientName,
            String bedCode,
            String situation,
            String background,
            String assessment,
            String recommendation,
            List<String> highRiskFlags,
            List<String> pendingTasks,
            List<String> alerts
    ) {
        public HandoverItem {
            highRiskFlags = highRiskFlags == null ? List.of() : List.copyOf(highRiskFlags);
            pendingTasks = pendingTasks == null ? List.of() : List.copyOf(pendingTasks);
            alerts = alerts == null ? List.of() : List.copyOf(alerts);
        }
    }

    public record HandoverReport(
            String wardId,
            String shiftCode,
            OffsetDateTime generatedAt,
            int patientCount,
            int criticalCount,
            List<HandoverItem> items
    ) {
        public HandoverReport {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
