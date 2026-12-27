package com.carelink.inpatient.application.order;

import jakarta.validation.constraints.Max;

import jakarta.validation.constraints.DecimalMax;

import jakarta.validation.Valid;

import jakarta.validation.constraints.Size;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 医嘱接口对象。字段对齐 06 的 Order / OrderItem / OrderExecutionPlan。
 * version 保持整数，避免被全局 Long 字符串序列化改掉。
 */
public final class OrderModels {

    private OrderModels() {
    }

    public record OrderItemInput(
            String itemType,
            String itemCode,
            String itemName,
            String externalItemId,
            String specification,
            @DecimalMax(value = "100000", message = "数量超出上限") BigDecimal quantity,
            String unit,
            @DecimalMax(value = "10000000", message = "单价超出上限") BigDecimal unitPrice,
            String dosage,
            String dosageUnit,
            String frequencyCode,
            String routeCode,
            @Max(value = 3650, message = "疗程天数超出上限") Integer durationDays,
            Boolean highRisk,
            Boolean skinTestRequired,
            JsonNode detail,
            Integer sortNo
    ) {
    }

    public record OrderCreateRequest(
            String orderType,
            OffsetDateTime startTime,
            @Valid @Size(max = 100, message = "医嘱明细不能超过100条") List<OrderItemInput> items,
            String source,
            String relatedIntentId,
            Boolean debtBypassFlag,
            Boolean isVerbal,
            Boolean dryRun,
            // D-01/D-03 服务端门禁理由：欠费绕过与急诊抢救/口头医嘱例外必填并审计，
            // debtBypassFlag/isVerbal 仅为客户端申请，是否成立由服务端判定。
            String debtBypassReason,
            String emergencyReason
    ) {
        /** 兼容旧构造：无门禁理由。 */
        public OrderCreateRequest(
                String orderType, OffsetDateTime startTime, List<OrderItemInput> items,
                String source, String relatedIntentId, Boolean debtBypassFlag,
                Boolean isVerbal, Boolean dryRun
        ) {
            this(orderType, startTime, items, source, relatedIntentId, debtBypassFlag,
                    isVerbal, dryRun, null, null);
        }
    }

    /** D-03 皮试结果录入：result 仅 NEGATIVE / POSITIVE，version 为医嘱明细版本（可选乐观锁）。 */
    public record SkinTestResultRequest(String result, Long version) {
    }

    public record VersionedActionRequest(Long version, String comment) {
    }

    public record ReasonRequest(String reason, Long version, String expectedStatus) {
    }

    public record OrderStopRequest(String reason, OffsetDateTime effectiveTime, Long version) {
    }

    public record OrderCancelRequest(String reason, Long version) {
    }

    public record OrderItem(
            String itemId,
            String itemType,
            String itemCode,
            String itemName,
            String externalItemId,
            @DecimalMax(value = "100000", message = "数量超出上限") BigDecimal quantity,
            String unit,
            @DecimalMax(value = "10000000", message = "单价超出上限") BigDecimal unitPrice,
            BigDecimal amount,
            String dosage,
            String frequencyCode,
            String routeCode,
            @Max(value = 3650, message = "疗程天数超出上限") Integer durationDays,
            Boolean highRisk,
            Boolean skinTestRequired,
            String skinTestResult,
            JsonNode detail,
            String status
    ) {
    }

    public record OrderExecutionPlan(
            String planId,
            String orderId,
            String orderItemId,
            LocalDate planDate,
            OffsetDateTime plannedTime,
            Integer sequenceNo,
            String cycleCode,
            BigDecimal plannedQuantity,
            String status,
            String taskId
    ) {
    }

    public record Order(
            String orderId,
            String orderNo,
            String encounterId,
            String doctorId,
            String orderType,
            String status,
            String source,
            String relatedIntentId,
            Boolean debtBypassFlag,
            Boolean isVerbal,
            OffsetDateTime startTime,
            OffsetDateTime createdAt,
            OffsetDateTime stopTime,
            String stopReason,
            String verifiedBy,
            OffsetDateTime verifiedAt,
            String rejectedBy,
            OffsetDateTime rejectedAt,
            String rejectReason,
            List<OrderItem> items,
            List<OrderExecutionPlan> executionPlans,
            Integer executionPlanCount,
            Integer taskCount,
            Integer version,
            // 展示姓名（沈组本地增量字段，查不到为 null，前端以编号副行兜底）
            String doctorName,
            String verifiedByName,
            String rejectedByName
    ) {
        /** 兼容旧构造：无展示姓名。 */
        public Order(
                String orderId, String orderNo, String encounterId, String doctorId,
                String orderType, String status, String source, String relatedIntentId,
                Boolean debtBypassFlag, Boolean isVerbal, OffsetDateTime startTime,
                OffsetDateTime createdAt, OffsetDateTime stopTime, String stopReason,
                String verifiedBy, OffsetDateTime verifiedAt, String rejectedBy,
                OffsetDateTime rejectedAt, String rejectReason, List<OrderItem> items,
                List<OrderExecutionPlan> executionPlans, Integer executionPlanCount,
                Integer taskCount, Integer version
        ) {
            this(orderId, orderNo, encounterId, doctorId, orderType, status, source,
                    relatedIntentId, debtBypassFlag, isVerbal, startTime, createdAt, stopTime,
                    stopReason, verifiedBy, verifiedAt, rejectedBy, rejectedAt, rejectReason,
                    items, executionPlans, executionPlanCount, taskCount, version,
                    null, null, null);
        }
    }
}
