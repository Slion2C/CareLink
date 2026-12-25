package com.carelink.inpatient.application.nursing;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Phase 4（issue #23）护理级别分期与按病情服务推荐的固定 API 契约 DTO。
 * ID 一律字符串传输，金额 BigDecimal 两位，时间 UTC 带偏移，effectiveDate 为业务日期。
 */
public final class CareLevelModels {

    private CareLevelModels() {
    }

    /** stage: EARLY | PROGRESSIVE | LATE；effectiveDate 形如 2026-12-25。 */
    public record CareLevelAssessmentRequest(
            String careLevelId,
            String stage,
            String basis,
            LocalDate effectiveDate
    ) {
    }

    /**
     * pendingEffective=true 表示 effectiveDate 在院内业务日期之后、尚未生效：
     * 不得作为当前级别展示或同步 encounter，到期后在评估查询/计费时才生效。
     */
    public record CareLevelAssessmentView(
            String id,
            String encounterId,
            String careLevelId,
            String careLevelName,
            String stage,
            String basis,
            LocalDate effectiveDate,
            String assessorId,
            String assessorName,
            OffsetDateTime assessedAt,
            boolean pendingEffective
    ) {
    }

    /**
     * current 为已生效评估中最新一条（effectiveDate 不晚于业务日期），无已生效评估时为 null；
     * pending 为下一条待生效评估（effectiveDate 最近的未来评估），无未来评估时为 null；
     * suggestedStage 按住院天数默认建议，suggestedCareLevelId 结合病情等级与分期建议，
     * 均为草稿建议，须护士评估确认后才落库；history 按 effectiveDate/assessedAt 倒序，
     * 待生效行以 pendingEffective 标注、不得混入当前级别。
     */
    public record CareLevelAssessmentSummary(
            CareLevelAssessmentView current,
            String suggestedStage,
            String suggestedCareLevelId,
            List<CareLevelAssessmentView> history,
            CareLevelAssessmentView pending
    ) {
    }

    /** category: NURSING | TREATMENT | MONITORING | EDUCATION。 */
    public record ServiceCandidate(
            String serviceCode,
            String serviceName,
            String category,
            BigDecimal unitPrice,
            String unit,
            int score,
            List<String> reasons,
            String suggestedFrequency
    ) {
    }

    /** engine: RULE（纯规则或 AI 降级）| HYBRID（AI 白名单重排成功）。只出草稿不落业务库。 */
    public record ServiceRecommendation(
            String recommendationId,
            String engine,
            OffsetDateTime generatedAt,
            OffsetDateTime expiresAt,
            List<ServiceCandidate> candidates
    ) {
    }

    public record ServiceConfirmItem(
            String serviceCode,
            String frequency
    ) {
    }

    public record ServiceConfirmRequest(
            String recommendationId,
            List<ServiceConfirmItem> items
    ) {
    }

    public record ServiceConfirmResult(
            List<String> createdTaskIds,
            int createdCount
    ) {
    }
}
