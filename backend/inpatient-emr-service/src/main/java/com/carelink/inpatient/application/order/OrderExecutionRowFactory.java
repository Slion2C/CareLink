package com.carelink.inpatient.application.order;

import com.carelink.inpatient.application.discharge.ChargeCatalog;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.application.order.OrderFrequencyPlanner.Slot;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 医嘱物化行工厂：由医嘱明细+频次槽位构造执行计划/护理任务/费用行（含医保拆分
 * 与审计戳），不落库。从 OrderExecutionMaterializer 抽出，物化编排只负责
 * 既有行索引、防重复与批量插入/取消。
 */
final class OrderExecutionRowFactory {

    private final InsuranceSplitService insuranceSplit;

    OrderExecutionRowFactory(InsuranceSplitService insuranceSplit) {
        this.insuranceSplit = insuranceSplit;
    }

    private static void stampNew(com.carelink.inpatient.infrastructure.persistence.entity.AuditedEntity row,
                                 Long actorId) {
        if (row.getId() == null) {
            row.setId(com.baomidou.mybatisplus.core.toolkit.IdWorker.getId());
        }
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC)
                .truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        row.setCreatedBy(actorId);
        row.setUpdatedBy(actorId);
        row.setVersion(0);
    }

    OrderExecutionPlanEntity newPlan(
            InpatientOrderEntity order,
            OrderItemEntity item,
            Slot slot,
            Long actorId
    ) {
        OrderExecutionPlanEntity plan = new OrderExecutionPlanEntity();
        plan.setOrderId(order.getId());
        plan.setOrderItemId(item.getId());
        plan.setPlanDate(slot.planDate());
        plan.setPlannedTime(slot.plannedTimeUtc());
        plan.setSequenceNo(slot.sequenceNo());
        plan.setCycleCode(slot.cycleCode());
        plan.setPlannedQuantity(item.getQuantity());
        plan.setStatus(OrderRules.TASK_CREATED);
        stampNew(plan, actorId);
        return plan;
    }

    ExecutionTaskEntity newTask(
            OrderExecutionPlanEntity plan,
            InpatientEncounterEntity encounter,
            OrderItemEntity item,
            Long actorId
    ) {
        ExecutionTaskEntity task = new ExecutionTaskEntity();
        task.setPlanId(plan.getId());
        task.setEncounterId(encounter.getId());
        task.setWardId(encounter.getWardId());
        task.setTaskType(OrderRules.taskType(item.getItemType(), item.getRouteCode()));
        task.setTitle(item.getItemName());
        task.setDescription(taskDescription(item));
        task.setShiftCode(OrderRules.shiftCode(plan.getPlannedTime()));
        task.setPlannedAt(plan.getPlannedTime());
        task.setStatus(OrderRules.PENDING);
        task.setHighRisk(item.getHighRisk() == null ? 0 : item.getHighRisk());
        task.setPoints(OrderRules.on(item.getHighRisk()) ? new BigDecimal("2.00") : new BigDecimal("1.00"));
        stampNew(task, actorId);
        return task;
    }

    InpatientChargeItemEntity newCharge(
            OrderExecutionPlanEntity plan,
            InpatientEncounterEntity encounter,
            OrderItemEntity item,
            Long actorId
    ) {
        BigDecimal quantity = plan.getPlannedQuantity() == null ? item.getQuantity() : plan.getPlannedQuantity();
        BigDecimal unitPrice = OrderRules.money(item.getUnitPrice());
        InpatientChargeItemEntity charge = new InpatientChargeItemEntity();
        charge.setChargeKey("ORD-PLAN-" + plan.getId());
        charge.setEncounterId(encounter.getId());
        charge.setSourceType(OrderRules.ORDER_ITEM);
        charge.setSourceId(plan.getId());
        charge.setItemCode(item.getItemCode());
        charge.setItemName(item.getItemName());
        charge.setQuantity(quantity);
        charge.setUnit(item.getUnit());
        charge.setUnitPrice(unitPrice);
        charge.setAmount(OrderRules.amount(quantity, unitPrice));
        charge.setChargeDate(plan.getPlanDate());
        charge.setStatus(OrderRules.UNBILLED);
        // 目录分类按医嘱 itemType，单价取医嘱明细 unitPrice 快照（前端不传价）；
        // 同步医保拆分与 flags，医保待确认时拆分金额留空。
        insuranceSplit.apply(charge, encounter.getInsuranceType(),
                ChargeCatalog.classify(OrderRules.ORDER_ITEM, item.getItemCode(), item.getItemType()));
        stampNew(charge, actorId);
        return charge;
    }

    static String taskDescription(OrderItemEntity item) {
        String dosage = item.getDosage() == null ? "" : item.getDosage().trim();
        String route = item.getRouteCode() == null ? "" : item.getRouteCode().trim();
        String text = (dosage + " " + route).trim();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= 1000 ? text : text.substring(0, 1000);
    }

}
