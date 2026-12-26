package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.order.OrderFrequencyPlanner.Slot;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderModels.OrderExecutionPlan;
import com.carelink.inpatient.application.order.OrderModels.OrderItem;
import com.carelink.inpatient.application.order.OrderModels.OrderItemInput;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class OrderViews {

    private OrderViews() {
    }

    static Order order(
            InpatientOrderEntity entity,
            List<OrderItemEntity> items,
            List<OrderExecutionPlanEntity> plans,
            Map<Long, Long> taskIds,
            ObjectMapper objectMapper
    ) {
        return order(entity, items, plans, taskIds, objectMapper, null, null, null);
    }

    static Order order(
            InpatientOrderEntity entity,
            List<OrderItemEntity> items,
            List<OrderExecutionPlanEntity> plans,
            Map<Long, Long> taskIds,
            ObjectMapper objectMapper,
            String doctorName,
            String verifiedByName,
            String rejectedByName
    ) {
        List<OrderItem> itemViews = new ArrayList<>();
        if (items != null) {
            for (OrderItemEntity item : items) {
                itemViews.add(item(item, objectMapper));
            }
        }
        List<OrderExecutionPlan> planViews = new ArrayList<>();
        int tasks = 0;
        if (plans != null) {
            for (OrderExecutionPlanEntity plan : plans) {
                Long taskId = plan.getId() == null || taskIds == null ? null : taskIds.get(plan.getId());
                if (taskId != null) {
                    tasks++;
                }
                planViews.add(plan(plan, taskId));
            }
        }
        return new Order(
                OrderRules.text(entity.getId()),
                entity.getOrderNo(),
                OrderRules.text(entity.getEncounterId()),
                OrderRules.text(entity.getDoctorId()),
                entity.getOrderType(),
                entity.getStatus(),
                entity.getSource(),
                OrderRules.text(entity.getRelatedIntentId()),
                OrderRules.on(entity.getDebtBypassFlag()),
                OrderRules.on(entity.getIsVerbal()),
                OrderRules.offset(entity.getStartTime()),
                OrderRules.offset(entity.getCreatedAt()),
                OrderRules.offset(entity.getStopTime()),
                entity.getStopReason(),
                OrderRules.text(entity.getVerifiedBy()),
                OrderRules.offset(entity.getVerifiedAt()),
                OrderRules.text(entity.getRejectedBy()),
                OrderRules.offset(entity.getRejectedAt()),
                entity.getRejectReason(),
                List.copyOf(itemViews),
                List.copyOf(planViews),
                planViews.size(),
                tasks,
                entity.getVersion() == null ? 0 : entity.getVersion(),
                doctorName,
                verifiedByName,
                rejectedByName
        );
    }

    static Order preview(
            String encounterId,
            String doctorId,
            PreparedOrder prepared,
            List<PreparedItem> items
    ) {
        return preview(encounterId, doctorId, null, prepared, items);
    }

    static Order preview(
            String encounterId,
            String doctorId,
            String doctorName,
            PreparedOrder prepared,
            List<PreparedItem> items
    ) {
        List<OrderItem> itemViews = new ArrayList<>();
        List<OrderExecutionPlan> plans = new ArrayList<>();
        for (PreparedItem item : items) {
            itemViews.add(new OrderItem(
                    null,
                    item.itemType(),
                    item.itemCode(),
                    item.itemName(),
                    OrderRules.text(item.externalItemId()),
                    item.quantity(),
                    item.unit(),
                    item.unitPrice(),
                    item.amount(),
                    item.dosage(),
                    item.frequencyCode(),
                    item.routeCode(),
                    item.durationDays(),
                    OrderRules.on(item.highRisk()),
                    OrderRules.on(item.skinTestRequired()),
                    item.skinTestResult(),
                    item.detail(),
                    OrderRules.ACTIVE
            ));
            for (Slot slot : item.slots()) {
                plans.add(new OrderExecutionPlan(
                        null,
                        null,
                        null,
                        slot.planDate(),
                        OrderRules.offset(slot.plannedTimeUtc()),
                        slot.sequenceNo(),
                        slot.cycleCode(),
                        item.quantity(),
                        OrderRules.PENDING,
                        null
                ));
            }
        }
        return new Order(
                null,
                null,
                encounterId,
                doctorId,
                prepared.orderType(),
                OrderRules.DRAFT,
                prepared.source(),
                OrderRules.text(prepared.relatedIntentId()),
                OrderRules.on(prepared.debtBypassFlag()),
                OrderRules.on(prepared.isVerbal()),
                OrderRules.offset(OrderRules.utc(prepared.startTime())),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.copyOf(itemViews),
                List.copyOf(plans),
                plans.size(),
                0,
                0,
                doctorName,
                null,
                null
        );
    }

    private static OrderItem item(OrderItemEntity entity, ObjectMapper objectMapper) {
        return new OrderItem(
                OrderRules.text(entity.getId()),
                entity.getItemType(),
                entity.getItemCode(),
                entity.getItemName(),
                OrderRules.text(entity.getExternalItemId()),
                entity.getQuantity(),
                entity.getUnit(),
                entity.getUnitPrice(),
                entity.getAmount(),
                entity.getDosage(),
                entity.getFrequencyCode(),
                entity.getRouteCode(),
                entity.getDurationDays(),
                OrderRules.on(entity.getHighRisk()),
                OrderRules.on(entity.getSkinTestRequired()),
                entity.getSkinTestResult(),
                ConfigJson.read(objectMapper, entity.getDetailJson()),
                entity.getStatus()
        );
    }

    private static OrderExecutionPlan plan(OrderExecutionPlanEntity entity, Long taskId) {
        return new OrderExecutionPlan(
                OrderRules.text(entity.getId()),
                OrderRules.text(entity.getOrderId()),
                OrderRules.text(entity.getOrderItemId()),
                entity.getPlanDate(),
                OrderRules.offset(entity.getPlannedTime()),
                entity.getSequenceNo(),
                entity.getCycleCode(),
                entity.getPlannedQuantity(),
                entity.getStatus(),
                OrderRules.text(taskId)
        );
    }

    record PreparedOrder(
            String orderType,
            String source,
            Long relatedIntentId,
            java.time.OffsetDateTime startTime,
            Integer debtBypassFlag,
            Integer isVerbal,
            boolean dryRun,
            String bypassReason
    ) {
        PreparedOrder(String orderType, String source, Long relatedIntentId,
                      java.time.OffsetDateTime startTime, Integer debtBypassFlag,
                      Integer isVerbal, boolean dryRun) {
            this(orderType, source, relatedIntentId, startTime, debtBypassFlag, isVerbal, dryRun, null);
        }

        PreparedOrder withGates(int debtBypass, int verbal, String reason) {
            return new PreparedOrder(orderType, source, relatedIntentId, startTime,
                    debtBypass, verbal, dryRun, reason);
        }
    }

    record PreparedItem(
            String itemType,
            String itemCode,
            String itemName,
            Long externalItemId,
            String specification,
            BigDecimal quantity,
            String unit,
            BigDecimal unitPrice,
            BigDecimal amount,
            String dosage,
            String dosageUnit,
            String frequencyCode,
            String routeCode,
            Integer durationDays,
            String detailJson,
            Integer highRisk,
            Integer skinTestRequired,
            String skinTestResult,
            com.fasterxml.jackson.databind.JsonNode detail,
            List<Slot> slots
    ) {
        static PreparedItem from(OrderItemInput input, String detailJson, com.fasterxml.jackson.databind.JsonNode detail, List<Slot> slots, String orderType) {
            BigDecimal quantity = OrderRules.quantity(input.quantity());
            BigDecimal unitPrice = OrderRules.unitPrice(input.unitPrice());
            String frequency = OrderRules.limit(input.frequencyCode(), 32, "频次", false);
            if (frequency != null) {
                frequency = frequency.toUpperCase();
            }
            Integer duration = input.durationDays();
            if (OrderRules.LONG.equals(orderType)) {
                if (frequency == null) {
                    frequency = "QD";
                }
                if (duration == null) {
                    duration = 1;
                }
            }
            // D-03：高危/皮试以服务端药品目录派生为下限，客户端只能加严不能降级
            // （自报 false 不能绕过目录高危/皮试标记；自报 true 的额外谨慎保留）。
            String itemType = OrderRules.oneOf(input.itemType(), OrderRules.ITEM_TYPES, "项目类型");
            OrderDrugCatalog.Derived catalog = OrderDrugCatalog.derive(
                    itemType, input.itemCode(), input.itemName());
            OrderDrugCatalog.Derived derived = new OrderDrugCatalog.Derived(
                    catalog.highRisk() || Boolean.TRUE.equals(input.highRisk()),
                    catalog.skinTestRequired() || Boolean.TRUE.equals(input.skinTestRequired()));
            boolean skin = derived.skinTestRequired();
            return new PreparedItem(
                    itemType,
                    OrderRules.limit(input.itemCode(), 64, "项目编码", true),
                    OrderRules.limit(input.itemName(), 255, "项目名称", true),
                    OrderRules.optionalId(input.externalItemId(), "共享域项目编号"),
                    OrderRules.limit(input.specification(), 255, "规格", false),
                    quantity,
                    OrderRules.limit(input.unit(), 16, "单位", false),
                    unitPrice,
                    OrderRules.amount(quantity, unitPrice),
                    OrderRules.limit(input.dosage(), 64, "单次剂量", false),
                    OrderRules.limit(input.dosageUnit(), 16, "剂量单位", false),
                    frequency,
                    OrderRules.limit(input.routeCode(), 32, "给药途径", false),
                    duration,
                    detailJson,
                    derived.highRisk() ? 1 : 0,
                    skin ? 1 : 0,
                    skin ? "PENDING" : null,
                    detail,
                    slots
            );
        }
    }
}
