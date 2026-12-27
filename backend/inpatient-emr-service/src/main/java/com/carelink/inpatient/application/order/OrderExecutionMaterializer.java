package com.carelink.inpatient.application.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.common.PersistenceFailures;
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
    private final OrderExecutionRowFactory rows;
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
        this.rows = new OrderExecutionRowFactory(insuranceSplit);
        this.sqlSession = sqlSession;
    }

    /** 批量插入分片大小，避免单条多值 INSERT 参数过多。 */
    private static final int BATCH_SIZE = 200;

    /**
     * 医嘱物化批量化：一次查既有计划/任务/费用（防重复物化），
     * 新计划/任务/费用分片多值 INSERT，不再逐槽位 select+insert。
     * 唯一键（计划 item+date+seq、任务 plan、费用 charge_key）仍兜底并发重复物化。
     */
    void materialize(
            InpatientOrderEntity order,
            InpatientEncounterEntity encounter,
            List<OrderItemEntity> items,
            AuthenticatedActor actor
    ) {
        Long actorId = OrderRules.actorId(actor);
        record PlannedSlot(OrderItemEntity item, Slot slot) {
        }
        List<PlannedSlot> planned = new ArrayList<>();
        for (OrderItemEntity item : items) {
            for (Slot slot : OrderFrequencyPlanner.split(
                    order.getOrderType(),
                    OrderRules.offset(order.getStartTime()),
                    item.getFrequencyCode(),
                    item.getDurationDays())) {
                planned.add(new PlannedSlot(item, slot));
            }
        }
        if (planned.isEmpty()) {
            return;
        }
        // 既有计划一次查回，按 (itemId, planDate, sequenceNo) 索引。
        List<Long> itemIds = items.stream().map(OrderItemEntity::getId).distinct().toList();
        Map<String, OrderExecutionPlanEntity> existingPlans = new HashMap<>();
        for (OrderExecutionPlanEntity plan : planMapper.selectList(
                new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                        .in(OrderExecutionPlanEntity::getOrderItemId, itemIds))) {
            existingPlans.put(planKey(plan.getOrderItemId(), plan.getPlanDate(), plan.getSequenceNo()), plan);
        }
        List<OrderExecutionPlanEntity> newPlans = new ArrayList<>();
        List<OrderExecutionPlanEntity> allPlans = new ArrayList<>(planned.size());
        Map<Long, OrderItemEntity> itemByPlanId = new HashMap<>();
        for (PlannedSlot plannedSlot : planned) {
            String key = planKey(plannedSlot.item().getId(), plannedSlot.slot().planDate(),
                    plannedSlot.slot().sequenceNo());
            OrderExecutionPlanEntity plan = existingPlans.get(key);
            if (plan == null) {
                plan = rows.newPlan(order, plannedSlot.item(), plannedSlot.slot(), actorId);
                existingPlans.put(key, plan);
                newPlans.add(plan);
            }
            allPlans.add(plan);
            itemByPlanId.put(plan.getId(), plannedSlot.item());
        }
        insertPlansBatch(newPlans);

        List<Long> planIds = allPlans.stream().map(OrderExecutionPlanEntity::getId).distinct().toList();
        java.util.Set<Long> plansWithTask = new java.util.HashSet<>();
        for (ExecutionTaskEntity task : taskMapper.selectList(
                new LambdaQueryWrapper<ExecutionTaskEntity>()
                        .in(ExecutionTaskEntity::getPlanId, planIds)
                        .select(ExecutionTaskEntity::getPlanId))) {
            plansWithTask.add(task.getPlanId());
        }
        List<String> chargeKeys = planIds.stream().map(id -> "ORD-PLAN-" + id).toList();
        java.util.Set<String> existingChargeKeys = new java.util.HashSet<>();
        for (InpatientChargeItemEntity charge : chargeMapper.selectList(
                new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .in(InpatientChargeItemEntity::getChargeKey, chargeKeys)
                        .select(InpatientChargeItemEntity::getChargeKey))) {
            existingChargeKeys.add(charge.getChargeKey());
        }

        List<ExecutionTaskEntity> newTasks = new ArrayList<>();
        List<InpatientChargeItemEntity> newCharges = new ArrayList<>();
        java.util.Set<Long> seenPlanIds = new java.util.HashSet<>();
        for (OrderExecutionPlanEntity plan : allPlans) {
            if (!seenPlanIds.add(plan.getId())) {
                continue;
            }
            OrderItemEntity item = itemByPlanId.get(plan.getId());
            if (!plansWithTask.contains(plan.getId())) {
                newTasks.add(rows.newTask(plan, encounter, item, actorId));
            }
            if (!existingChargeKeys.contains("ORD-PLAN-" + plan.getId())) {
                newCharges.add(rows.newCharge(plan, encounter, item, actorId));
            }
        }
        insertTasksBatch(newTasks);
        insertChargesBatch(newCharges);
    }

    private static String planKey(Long itemId, java.time.LocalDate planDate, Integer sequenceNo) {
        return itemId + "|" + planDate + "|" + sequenceNo;
    }

    private void insertPlansBatch(List<OrderExecutionPlanEntity> rows) {
        for (int from = 0; from < rows.size(); from += BATCH_SIZE) {
            List<OrderExecutionPlanEntity> chunk = rows.subList(from, Math.min(from + BATCH_SIZE, rows.size()));
            insertBatchRows(() -> planMapper.insertBatch(chunk), chunk.size(), DUPLICATE_PLAN);
        }
    }

    private void insertTasksBatch(List<ExecutionTaskEntity> rows) {
        for (int from = 0; from < rows.size(); from += BATCH_SIZE) {
            List<ExecutionTaskEntity> chunk = rows.subList(from, Math.min(from + BATCH_SIZE, rows.size()));
            insertBatchRows(() -> taskMapper.insertBatch(chunk), chunk.size(), DUPLICATE_TASK);
        }
    }

    private void insertChargesBatch(List<InpatientChargeItemEntity> rows) {
        for (int from = 0; from < rows.size(); from += BATCH_SIZE) {
            List<InpatientChargeItemEntity> chunk = rows.subList(from, Math.min(from + BATCH_SIZE, rows.size()));
            insertBatchRows(() -> chargeMapper.insertBatch(chunk), chunk.size(), DUPLICATE_CHARGE);
        }
    }

    OrderExecutionPlanEntity insertPlan(
            InpatientOrderEntity order,
            OrderItemEntity item,
            Slot slot,
            Long actorId
    ) {
        OrderExecutionPlanEntity plan = rows.newPlan(order, item, slot, actorId);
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
        ExecutionTaskEntity task = rows.newTask(plan, encounter, item, actorId);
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
        InpatientChargeItemEntity charge = rows.newCharge(plan, encounter, item, actorId);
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

    static void insertBatchRows(java.util.function.IntSupplier action, int expected, String duplicateMessage) {
        int rows = PersistenceFailures.insert(action, duplicateMessage);
        if (rows != expected) {
            throw new IllegalStateException("批量插入行数不一致: " + rows + "/" + expected);
        }
    }

    static void insertRow(java.util.function.IntSupplier action, String duplicateMessage) {
        int rows = PersistenceFailures.insert(action, duplicateMessage);
        if (rows != 1) {
            throw new IllegalStateException("插入没有写入一行");
        }
    }
}
