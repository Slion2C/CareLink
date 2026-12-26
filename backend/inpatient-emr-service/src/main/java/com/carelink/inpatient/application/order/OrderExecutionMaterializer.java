package com.carelink.inpatient.application.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.discharge.ChargeCatalog;
import com.carelink.inpatient.application.discharge.ChargeVoidPolicy;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.application.order.OrderFrequencyPlanner.Slot;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class OrderExecutionMaterializer {

    private static final String DUPLICATE_ITEM = "医嘱明细冲突";
    private static final String DUPLICATE_PLAN = "执行计划已存在";
    private static final String DUPLICATE_TASK = "护理任务已存在";
    private static final String DUPLICATE_CHARGE = "费用项已存在";

    private final OrderItemMapper itemMapper;
    private final OrderExecutionPlanMapper planMapper;
    private final ExecutionTaskMapper taskMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final InsuranceSplitService insuranceSplit;
    final SqlSession sqlSession;

    public OrderExecutionMaterializer(
            OrderItemMapper itemMapper,
            OrderExecutionPlanMapper planMapper,
            ExecutionTaskMapper taskMapper,
            InpatientChargeItemMapper chargeMapper,
            InsuranceSplitService insuranceSplit,
            SqlSession sqlSession
    ) {
        this.itemMapper = itemMapper;
        this.planMapper = planMapper;
        this.taskMapper = taskMapper;
        this.chargeMapper = chargeMapper;
        this.insuranceSplit = insuranceSplit;
        this.sqlSession = sqlSession;
    }

    void materialize(
            InpatientOrderEntity order,
            InpatientEncounterEntity encounter,
            List<OrderItemEntity> items,
            AuthenticatedActor actor
    ) {
        Long actorId = OrderRules.actorId(actor);
        for (OrderItemEntity item : items) {
            List<Slot> slots = OrderFrequencyPlanner.split(
                    order.getOrderType(),
                    OrderRules.offset(order.getStartTime()),
                    item.getFrequencyCode(),
                    item.getDurationDays()
            );
            for (Slot slot : slots) {
                OrderExecutionPlanEntity plan = findPlan(item.getId(), slot);
                if (plan == null) {
                    plan = insertPlan(order, item, slot, actorId);
                }
                ensureTask(plan, encounter, item, actorId);
                ensureCharge(plan, encounter, item, actorId);
            }
        }
    }

    OrderExecutionPlanEntity insertPlan(
            InpatientOrderEntity order,
            OrderItemEntity item,
            Slot slot,
            Long actorId
    ) {
        OrderExecutionPlanEntity plan = new OrderExecutionPlanEntity();
        plan.setVersion(0);
        plan.setOrderId(order.getId());
        plan.setOrderItemId(item.getId());
        plan.setPlanDate(slot.planDate());
        plan.setPlannedTime(slot.plannedTimeUtc());
        plan.setSequenceNo(slot.sequenceNo());
        plan.setCycleCode(slot.cycleCode());
        plan.setPlannedQuantity(item.getQuantity());
        plan.setStatus(OrderRules.TASK_CREATED);
        plan.setCreatedBy(actorId);
        plan.setUpdatedBy(actorId);
        insertRow(() -> planMapper.insert(plan), DUPLICATE_PLAN);
        return plan;
    }

    OrderExecutionPlanEntity findPlan(Long itemId, Slot slot) {
        return planMapper.selectOne(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getOrderItemId, itemId)
                .eq(OrderExecutionPlanEntity::getPlanDate, slot.planDate())
                .eq(OrderExecutionPlanEntity::getSequenceNo, slot.sequenceNo()));
    }

    void ensureTask(
            OrderExecutionPlanEntity plan,
            InpatientEncounterEntity encounter,
            OrderItemEntity item,
            Long actorId
    ) {
        Long existing = taskMapper.selectCount(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getPlanId, plan.getId()));
        if (existing != null && existing > 0) {
            return;
        }
        ExecutionTaskEntity task = new ExecutionTaskEntity();
        task.setVersion(0);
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
        task.setCreatedBy(actorId);
        task.setUpdatedBy(actorId);
        insertRow(() -> taskMapper.insert(task), DUPLICATE_TASK);
    }

    void ensureCharge(
            OrderExecutionPlanEntity plan,
            InpatientEncounterEntity encounter,
            OrderItemEntity item,
            Long actorId
    ) {
        String chargeKey = "ORD-PLAN-" + plan.getId();
        Long existing = chargeMapper.selectCount(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getChargeKey, chargeKey));
        if (existing != null && existing > 0) {
            return;
        }
        BigDecimal quantity = plan.getPlannedQuantity() == null ? item.getQuantity() : plan.getPlannedQuantity();
        BigDecimal unitPrice = OrderRules.money(item.getUnitPrice());
        InpatientChargeItemEntity charge = new InpatientChargeItemEntity();
        charge.setVersion(0);
        charge.setChargeKey(chargeKey);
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
        charge.setCreatedBy(actorId);
        charge.setUpdatedBy(actorId);
        insertRow(() -> chargeMapper.insert(charge), DUPLICATE_CHARGE);
    }

    void cancelOpenPlans(long orderId, LocalDateTime effectiveUtc, Long actorId) {
        List<OrderExecutionPlanEntity> plans = plansOf(orderId);
        if (plans.isEmpty()) {
            return;
        }
        List<Long> planIds = new ArrayList<>();
        for (OrderExecutionPlanEntity plan : plans) {
            planIds.add(plan.getId());
        }
        Map<Long, List<ExecutionTaskEntity>> tasksByPlan = new HashMap<>();
        for (ExecutionTaskEntity task : taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .in(ExecutionTaskEntity::getPlanId, planIds))) {
            tasksByPlan.computeIfAbsent(task.getPlanId(), key -> new ArrayList<>()).add(task);
        }
        List<Long> cancelled = new ArrayList<>();
        for (OrderExecutionPlanEntity plan : plans) {
            if (!OrderRules.OPEN_PLAN_STATUSES.contains(plan.getStatus())) {
                continue;
            }
            if (effectiveUtc != null && plan.getPlannedTime() != null && plan.getPlannedTime().isBefore(effectiveUtc)) {
                continue;
            }
            List<ExecutionTaskEntity> tasks = tasksByPlan.getOrDefault(plan.getId(), List.of());
            if (!tasks.isEmpty() && tasks.stream().anyMatch(task -> !unstarted(task))) {
                continue;
            }
            plan.setStatus(OrderRules.CANCELLED);
            plan.setUpdatedBy(actorId);
            touchPlan(plan);
            cancelled.add(plan.getId());
            for (ExecutionTaskEntity task : tasks) {
                task.setStatus(OrderRules.CANCELLED);
                task.setUpdatedBy(actorId);
                touchTask(task);
            }
        }
        if (cancelled.isEmpty()) {
            return;
        }
        // Phase 5：停嘱取消未执行计划并退费——UNBILLED 作废，已提交/已结算不自动退、仅记录。
        for (InpatientChargeItemEntity charge : chargeMapper.selectList(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getSourceType, OrderRules.ORDER_ITEM)
                .in(InpatientChargeItemEntity::getSourceId, cancelled))) {
            if (ChargeVoidPolicy.apply(charge, "停嘱取消未执行计划，作废该次费用", actorId)
                    != ChargeVoidPolicy.Outcome.UNCHANGED) {
                touchCharge(charge);
            }
        }
    }

    static boolean unstarted(ExecutionTaskEntity task) {
        return task != null && OrderRules.CANCELLABLE_TASK_STATUSES.contains(task.getStatus());
    }

    void cancelItems(long orderId, String reason, Long actorId) {
        for (OrderItemEntity item : itemsOf(orderId)) {
            if (OrderRules.CANCELLED.equals(item.getStatus())) {
                continue;
            }
            item.setStatus(OrderRules.CANCELLED);
            item.setCancelReason(reason);
            item.setUpdatedBy(actorId);
            touchItem(item);
        }
    }

    List<OrderItemEntity> itemsOf(long orderId) {
        return itemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                .eq(OrderItemEntity::getOrderId, orderId)
                .orderByAsc(OrderItemEntity::getId));
    }

    List<OrderExecutionPlanEntity> plansOf(long orderId) {
        return planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getOrderId, orderId)
                .orderByAsc(OrderExecutionPlanEntity::getPlanDate)
                .orderByAsc(OrderExecutionPlanEntity::getSequenceNo)
                .orderByAsc(OrderExecutionPlanEntity::getId));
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

    void touchItem(OrderItemEntity item) {
        PersistenceFailures.update(() -> itemMapper.updateById(item), DUPLICATE_ITEM);
    }

    void touchPlan(OrderExecutionPlanEntity plan) {
        PersistenceFailures.update(() -> planMapper.updateById(plan), DUPLICATE_PLAN);
    }

    void touchTask(ExecutionTaskEntity task) {
        PersistenceFailures.update(() -> taskMapper.updateById(task), DUPLICATE_TASK);
    }

    void touchCharge(InpatientChargeItemEntity charge) {
        PersistenceFailures.update(() -> chargeMapper.updateById(charge), DUPLICATE_CHARGE);
    }

    static void insertRow(java.util.function.IntSupplier action, String duplicateMessage) {
        int rows = PersistenceFailures.insert(action, duplicateMessage);
        if (rows != 1) {
            throw new IllegalStateException("插入没有写入一行");
        }
    }
}
