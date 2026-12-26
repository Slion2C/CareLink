package com.carelink.inpatient.application.bed;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class BedModels {

    private BedModels() {
    }

    public record BedRecommendationRequest(
            String careLevelId,
            String roomTypePreferenceId,
            Boolean isolationRequired,
            String isolationType,
            Boolean preferCostEfficient,
            String expectedAdmissionTime
    ) {
    }

    public record BedCandidate(
            int rank,
            String bedId,
            String bedCode,
            String roomId,
            String roomNo,
            String wardId,
            String roomType,
            int score,
            List<String> reasons,
            List<String> hardConstraints,
            BigDecimal estimatedDailyFee,
            // 展示名称（沈组本地增量字段，查不到为 null）
            String wardName
    ) {
        /** 兼容旧构造：无病区名称。 */
        public BedCandidate(
                int rank, String bedId, String bedCode, String roomId, String roomNo,
                String wardId, String roomType, int score, List<String> reasons,
                List<String> hardConstraints, BigDecimal estimatedDailyFee
        ) {
            this(rank, bedId, bedCode, roomId, roomNo, wardId, roomType, score, reasons,
                    hardConstraints, estimatedDailyFee, null);
        }
    }

    public record BedRecommendation(
            String recommendationId,
            String encounterId,
            String engine,
            List<BedCandidate> candidates,
            OffsetDateTime expiresAt,
            BigDecimal confidence,
            OffsetDateTime generatedAt
    ) {
    }

    public record BedAssignmentRequest(
            String bedId,
            String recommendationId,
            String assignmentType,
            String reason,
            Long version
    ) {
    }

    public record BedAssignment(
            String assignmentId,
            String encounterId,
            String bedId,
            String wardId,
            String roomId,
            String assignmentType,
            String status,
            String recommendationId,
            String approvalLevel,
            String secondaryApprovedBy,
            OffsetDateTime secondaryApprovedAt,
            String reason,
            String assignedBy,
            OffsetDateTime reservedAt,
            OffsetDateTime startedAt,
            OffsetDateTime endedAt
    ) {
    }

    public record ReasonRequest(String reason, Long version, String expectedStatus) {
    }

    /** Phase 2 跨病区调配推荐请求（可空体）。 */
    public record TransferRecommendationRequest(
            Boolean preferCostEfficient,
            Boolean includeAddBed
    ) {
    }

    public record TransferDoctorCandidate(
            int rank,
            String doctorId,
            String doctorName,
            String departmentId,
            String title,
            List<String> specialtyMatch,
            int activePatientCount,
            int score,
            List<String> reasons
    ) {
    }

    public record TransferBedCandidate(
            int rank,
            String bedId,
            String bedCode,
            String roomId,
            String roomNo,
            String wardId,
            String wardName,
            String departmentId,
            boolean sameDepartment,
            boolean sameWard,
            String roomType,
            int score,
            List<String> reasons,
            BigDecimal estimatedDailyFee,
            BigDecimal dailyFeeDelta,
            boolean requiresChiefApproval,
            List<TransferDoctorCandidate> doctorCandidates
    ) {
    }

    /**
     * 调配加床方案。日费三字段供前端在执行前提示（问题 5）：
     * estimatedDailyFee 为临时床拟收日费（创建时未单独定价则回退标准床价）、
     * standardDailyFee 为该病房房型标准床日费、dailyFeeDelta 为两者差价
     * （正数表示加床比标准床贵）。旧构造器保留兼容未填日费的调用方，三字段为空。
     */
    public record AddBedOption(
            String wardId,
            String wardName,
            String departmentId,
            String roomId,
            String roomNo,
            boolean canAdd,
            boolean requiresChiefApproval,
            String reason,
            BigDecimal estimatedDailyFee,
            BigDecimal standardDailyFee,
            BigDecimal dailyFeeDelta
    ) {
        public AddBedOption(
                String wardId,
                String wardName,
                String departmentId,
                String roomId,
                String roomNo,
                boolean canAdd,
                boolean requiresChiefApproval,
                String reason
        ) {
            this(wardId, wardName, departmentId, roomId, roomNo, canAdd, requiresChiefApproval,
                    reason, null, null, null);
        }
    }

    public record TransferRecommendation(
            String recommendationId,
            String encounterId,
            String engine,
            String currentWardId,
            String currentWardName,
            BigDecimal currentDailyFee,
            List<TransferBedCandidate> candidates,
            List<AddBedOption> addBedOptions,
            OffsetDateTime expiresAt,
            OffsetDateTime generatedAt
    ) {
    }

    public record TemporaryBedRequest(
            String roomId,
            String bedCode,
            String reason,
            String expectedReleaseDate,
            BigDecimal dailyFee
    ) {
    }

    /**
     * 临时加床日费的落库与取价口径（问题 5）。
     *
     * <p>bed 表无 daily_fee 列（正式目录接入前不加表/列，契约计数不变），
     * 创建时传入的 dailyFee 以可读标记写在 bed.remark 头部（与超上限审批标记
     * 同一既有做法），计费与床位展示据此取价；标记本身是中文说明，
     * 即使被原样展示也不暴露内部编码。</p>
     *
     * <p>取价回退规则：加床且标记存在 -> 按标记日费（含显式 0 元）；
     * 加床但无标记（创建时 dailyFee 为空或存量加床）-> 回退所在病房房型
     * 标准床日费，避免漏收，前端加床弹窗须提示该回退；正式床 -> 标准床日费。</p>
     */
    public static final class TemporaryBedFee {

        private static final Pattern MARKER =
                Pattern.compile("（临时床日费¥([0-9]+(?:\\.[0-9]{1,2})?)/日）");

        private TemporaryBedFee() {
        }

        /** 把日费标记拼到加床原因头部；先剥掉原因里自带的同名标记防伪造/重复。 */
        public static String remarkWithFee(String reason, BigDecimal dailyFee) {
            String body = stripMarker(reason == null ? "" : reason);
            if (dailyFee == null) {
                return body;
            }
            return "（临时床日费¥" + dailyFee.setScale(2, RoundingMode.HALF_UP).toPlainString()
                    + "/日）" + body;
        }

        /** 解析 remark 中的临时床日费；无标记返回 null（走标准价回退）。 */
        public static BigDecimal feeOf(String remark) {
            if (remark == null) {
                return null;
            }
            Matcher matcher = MARKER.matcher(remark);
            return matcher.find()
                    ? new BigDecimal(matcher.group(1)).setScale(2, RoundingMode.HALF_UP)
                    : null;
        }

        /** 展示用备注：去掉日费标记，只留加床原因原文。 */
        public static String stripMarker(String remark) {
            if (remark == null) {
                return null;
            }
            return MARKER.matcher(remark).replaceAll("");
        }

        /** 床位日费取价：加床优先标记价，无标记/正式床回退房型标准价。 */
        public static BigDecimal resolveDailyFee(boolean addedBed, String remark, BigDecimal standardFee) {
            if (addedBed) {
                BigDecimal fee = feeOf(remark);
                if (fee != null) {
                    return fee;
                }
            }
            return standardFee == null ? null : standardFee.setScale(2, RoundingMode.HALF_UP);
        }
    }
}
