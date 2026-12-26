package com.carelink.inpatient.application.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.common.DisplayNameResolver;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderExecutionPlanEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderExecutionPlanMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.interfaces.rest.PageResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class OrderQueryService {

    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper itemMapper;
    private final OrderExecutionPlanMapper planMapper;
    private final ExecutionTaskMapper taskMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final DisplayNameResolver displayNames;

    @Autowired
    public OrderQueryService(
            InpatientOrderMapper orderMapper,
            OrderItemMapper itemMapper,
            OrderExecutionPlanMapper planMapper,
            ExecutionTaskMapper taskMapper,
            InpatientEncounterMapper encounterMapper,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            DisplayNameResolver displayNames
    ) {
        this.orderMapper = orderMapper;
        this.itemMapper = itemMapper;
        this.planMapper = planMapper;
        this.taskMapper = taskMapper;
        this.encounterMapper = encounterMapper;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.displayNames = displayNames;
    }

    /** 兼容既有单元测试直接构造：无姓名解析器时展示姓名为空，前端以编号副行兜底。 */
    public OrderQueryService(
            InpatientOrderMapper orderMapper,
            OrderItemMapper itemMapper,
            OrderExecutionPlanMapper planMapper,
            ExecutionTaskMapper taskMapper,
            InpatientEncounterMapper encounterMapper,
            ObjectMapper objectMapper,
            SqlSession sqlSession
    ) {
        this.orderMapper = orderMapper;
        this.itemMapper = itemMapper;
        this.planMapper = planMapper;
        this.taskMapper = taskMapper;
        this.encounterMapper = encounterMapper;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.displayNames = null;
    }

    public PageResult<Order> list(String encounterId, String status, String orderType, int page, int size) {
        ActorContext.requireStaff();
        long id = OrderRules.parseId(encounterId, "住院记录编号");
        int pageNo = OrderRules.page(page);
        int pageSize = OrderRules.size(size);
        String state = OrderRules.optionalOneOf(status, OrderRules.ORDER_STATUSES, "医嘱状态");
        String type = OrderRules.optionalOneOf(orderType, OrderRules.ORDER_TYPES, "医嘱类型");
        flush();
        requireEncounter(id);
        QueryWrapper<InpatientOrderEntity> query = new QueryWrapper<InpatientOrderEntity>()
                .eq("encounter_id", id);
        if (state != null) {
            query.eq("status", state);
        }
        if (type != null) {
            query.eq("order_type", type);
        }
        // 医嘱队列排序（分页前在数据库完成，保证待处理不被截断）：
        // 待护士校对最优先，其次待医生处理（已驳回）、执行中；草稿与已完成/已停止/已取消沉底。
        // 同状态内 STAT（紧急/临时）优先于长期、备用；再按开立时间倒序、编号倒序稳定排序。
        query.orderByAsc("CASE status"
                        + " WHEN 'PENDING_VERIFY' THEN 0"
                        + " WHEN 'RETURNED' THEN 1"
                        + " WHEN 'ACTIVE' THEN 2"
                        + " WHEN 'DRAFT' THEN 3"
                        + " WHEN 'COMPLETED' THEN 4"
                        + " WHEN 'STOPPED' THEN 5"
                        + " WHEN 'CANCELLED' THEN 6"
                        + " ELSE 7 END")
                .orderByAsc("CASE order_type"
                        + " WHEN 'STAT' THEN 0"
                        + " WHEN 'LONG' THEN 1"
                        + " WHEN 'PRN' THEN 2"
                        + " ELSE 3 END")
                .orderByDesc("created_at")
                .orderByDesc("id");
        Page<InpatientOrderEntity> result = orderMapper.selectPage(new Page<>(pageNo, pageSize), query);
        // 整页批量补开立医生/校对护士/驳回护士姓名，避免逐条查名。
        Map<String, String> doctorNames = displayNames == null ? Map.of()
                : displayNames.doctorNames(result.getRecords().stream()
                        .map(order -> OrderRules.text(order.getDoctorId())).toList());
        List<String> nurseIds = new ArrayList<>();
        result.getRecords().forEach(order -> {
            nurseIds.add(OrderRules.text(order.getVerifiedBy()));
            nurseIds.add(OrderRules.text(order.getRejectedBy()));
        });
        Map<String, String> nurseNames = displayNames == null ? Map.of()
                : displayNames.nurseNames(nurseIds);
        List<Order> items = new ArrayList<>();
        for (InpatientOrderEntity order : result.getRecords()) {
            items.add(assemble(order,
                    doctorNames.get(OrderRules.text(order.getDoctorId())),
                    nurseNames.get(OrderRules.text(order.getVerifiedBy())),
                    nurseNames.get(OrderRules.text(order.getRejectedBy()))));
        }
        return PageResult.of(items, pageNo, pageSize, result.getTotal());
    }

    public Order get(String orderId) {
        ActorContext.requireStaff();
        flush();
        return load(OrderRules.parseId(orderId, "医嘱编号"));
    }

    Order load(long orderId) {
        flush();
        return assemble(requireOrder(orderId));
    }

    private Order assemble(InpatientOrderEntity order) {
        if (displayNames == null) {
            return assemble(order, null, null, null);
        }
        return assemble(order,
                displayNames.doctorName(OrderRules.text(order.getDoctorId())),
                displayNames.nurseName(OrderRules.text(order.getVerifiedBy())),
                displayNames.nurseName(OrderRules.text(order.getRejectedBy())));
    }

    private Order assemble(
            InpatientOrderEntity order, String doctorName,
            String verifiedByName, String rejectedByName) {
        List<OrderItemEntity> items = itemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                .eq(OrderItemEntity::getOrderId, order.getId())
                .orderByAsc(OrderItemEntity::getId));
        List<OrderExecutionPlanEntity> plans = planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getOrderId, order.getId())
                .orderByAsc(OrderExecutionPlanEntity::getPlanDate)
                .orderByAsc(OrderExecutionPlanEntity::getSequenceNo)
                .orderByAsc(OrderExecutionPlanEntity::getId));
        return OrderViews.order(order, items, plans, taskIds(plans), objectMapper,
                doctorName, verifiedByName, rejectedByName);
    }

    private Map<Long, Long> taskIds(List<OrderExecutionPlanEntity> plans) {
        List<Long> ids = new ArrayList<>();
        for (OrderExecutionPlanEntity plan : plans) {
            if (plan.getId() != null) {
                ids.add(plan.getId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> taskIds = new HashMap<>();
        for (ExecutionTaskEntity task : taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .in(ExecutionTaskEntity::getPlanId, ids))) {
            taskIds.putIfAbsent(task.getPlanId(), task.getId());
        }
        return taskIds;
    }

    private InpatientOrderEntity requireOrder(long id) {
        InpatientOrderEntity order = orderMapper.selectById(id);
        if (order == null) {
            throw new DomainExceptions.ResourceNotFoundException("医嘱不存在");
        }
        return order;
    }

    private void requireEncounter(long id) {
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
    }

    private void flush() {
        sqlSession.clearCache();
    }
}
