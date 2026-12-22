package com.carelink.inpatient.application.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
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
        LambdaQueryWrapper<InpatientOrderEntity> query = new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, id);
        if (state != null) {
            query.eq(InpatientOrderEntity::getStatus, state);
        }
        if (type != null) {
            query.eq(InpatientOrderEntity::getOrderType, type);
        }
        query.orderByDesc(InpatientOrderEntity::getCreatedAt).orderByDesc(InpatientOrderEntity::getId);
        Page<InpatientOrderEntity> result = orderMapper.selectPage(new Page<>(pageNo, pageSize), query);
        List<Order> items = new ArrayList<>();
        for (InpatientOrderEntity order : result.getRecords()) {
            items.add(assemble(order));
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
        List<OrderItemEntity> items = itemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                .eq(OrderItemEntity::getOrderId, order.getId())
                .orderByAsc(OrderItemEntity::getId));
        List<OrderExecutionPlanEntity> plans = planMapper.selectList(new LambdaQueryWrapper<OrderExecutionPlanEntity>()
                .eq(OrderExecutionPlanEntity::getOrderId, order.getId())
                .orderByAsc(OrderExecutionPlanEntity::getPlanDate)
                .orderByAsc(OrderExecutionPlanEntity::getSequenceNo)
                .orderByAsc(OrderExecutionPlanEntity::getId));
        return OrderViews.order(order, items, plans, taskIds(plans), objectMapper);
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
