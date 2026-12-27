package com.carelink.inpatient.application.order;
import com.carelink.inpatient.application.admission.AdmissionRules;
import com.carelink.inpatient.application.compensation.CompensationEnqueuer;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.application.order.OrderModels.Order;
import com.carelink.inpatient.application.order.OrderViews.PreparedItem;
import com.carelink.inpatient.application.order.OrderViews.PreparedOrder;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 医嘱落库与通知下沉：医嘱/明细行插入（医嘱号重试生成）、乐观锁更新与
 * 校对/驳回通知（失败只记日志不回滚状态）。从 OrderCommandService 抽出，
 * 编排层只负责角色/门禁/过敏复核与事务边界；插入与更新在调用方事务内执行。
 */
final class OrderCommandWriter {
    private static final Logger log = LoggerFactory.getLogger(OrderCommandWriter.class);
    private static final String DUPLICATE_ORDER = "医嘱号已存在";
    private static final String DUPLICATE_ITEM = "医嘱明细冲突";
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper itemMapper;
    private final NotificationPort notificationPort;
    private CompensationEnqueuer compensationEnqueuer;

    void setCompensationEnqueuer(CompensationEnqueuer compensationEnqueuer) {
        this.compensationEnqueuer = compensationEnqueuer;
    }
    private final StaffPort staffPort;
    private final Clock clock;
    private final String nodeToken;
    private final AtomicInteger sequences = new AtomicInteger();

    OrderCommandWriter(InpatientOrderMapper orderMapper, OrderItemMapper itemMapper,
            NotificationPort notificationPort, StaffPort staffPort, Clock clock) {
        this.orderMapper = orderMapper;
        this.itemMapper = itemMapper;
        this.notificationPort = notificationPort;
        this.staffPort = staffPort;
        this.clock = clock;
        this.nodeToken = AdmissionRules.nodeToken(new SecureRandom());
    }

    long insertOrder(AuthenticatedActor actor, StaffPort.DoctorBrief doctor,
            InpatientEncounterEntity encounter, PreparedOrder prepared, List<PreparedItem> items) {
        Long actorId = OrderRules.actorId(actor);
        InpatientOrderEntity order = new InpatientOrderEntity();
        order.setVersion(0);
        order.setEncounterId(encounter.getId());
        order.setDoctorId(Long.valueOf(doctor.doctorId()));
        order.setOrderType(prepared.orderType());
        order.setStatus(OrderRules.DRAFT);
        order.setSource(prepared.source());
        order.setRelatedIntentId(prepared.relatedIntentId());
        order.setStartTime(OrderRules.utc(prepared.startTime()));
        order.setDebtBypassFlag(prepared.debtBypassFlag());
        order.setIsVerbal(prepared.isVerbal());
        order.setBypassReason(prepared.bypassReason());
        order.setCreatedBy(actorId);
        order.setUpdatedBy(actorId);
        AdmissionRules.insertRetryingNumber(() -> {
                    order.setId(null);
                    order.setOrderNo(OrderRules.orderNo(clock.instant(), nodeToken, sequences.incrementAndGet()));
                }, () -> orderMapper.insert(order), order::getOrderNo, DUPLICATE_ORDER, DUPLICATE_ORDER);
        for (PreparedItem item : items) {
            OrderItemEntity row = new OrderItemEntity();
            row.setVersion(0);
            row.setOrderId(order.getId());
            row.setItemType(item.itemType());
            row.setItemCode(item.itemCode());
            row.setItemName(item.itemName());
            row.setExternalItemId(item.externalItemId());
            row.setSpecification(item.specification());
            row.setQuantity(item.quantity());
            row.setUnit(item.unit());
            row.setUnitPrice(item.unitPrice());
            row.setAmount(item.amount());
            row.setDosage(item.dosage());
            row.setDosageUnit(item.dosageUnit());
            row.setFrequencyCode(item.frequencyCode());
            row.setRouteCode(item.routeCode());
            row.setDurationDays(item.durationDays());
            row.setDetailJson(item.detailJson());
            row.setStatus(OrderRules.ACTIVE);
            row.setHighRisk(item.highRisk());
            row.setSkinTestRequired(item.skinTestRequired());
            row.setSkinTestResult(item.skinTestResult());
            row.setCreatedBy(actorId);
            row.setUpdatedBy(actorId);
            OrderExecutionMaterializer.insertRow(() -> itemMapper.insert(row), DUPLICATE_ITEM);
        }
        return order.getId();
    }
    void notifyOrderingDoctor(InpatientOrderEntity order, InpatientEncounterEntity encounter, Order saved) {
        try {
            StaffPort.DoctorBrief doctor = staffPort.getDoctor(
                    OrderRules.text(order.getDoctorId()),
                    OrderRules.text(encounter.getAdmittingDepartmentId())
            );
            if (doctor.userId() == null || doctor.userId().isBlank()) {
                log.warn("开立医生没有登录账号，驳回通知已跳过: orderId={}", saved.orderId());
                return;
            }
            notifyQuietly(List.of(doctor.userId()), NotificationPort.TEMPLATE_NURSING_TASK,
                    Map.of("orderId", saved.orderId(), "status", saved.status(), "action", "ORDER_RETURNED"), saved.orderId());
        } catch (RuntimeException ex) {
            log.warn("驳回通知失败，医嘱状态已保存: orderId={}, {}", saved.orderId(), ex.getMessage());
        }
    }
    void notifyQuietly(List<String> userIds, String template, Map<String, String> params, String orderId) {
        try {
            if (userIds == null || userIds.isEmpty() || orderId == null) {
                log.warn("医嘱通知缺少收件人或医嘱编号: orderId={}", orderId);
                return;
            }
            String idempotencyKey = IdempotencyKeys.fit(template + ":ORDER:" + orderId + ":"
                    + java.util.UUID.randomUUID().toString().replace("-", ""));
            try {
                notificationPort.sendBatch(userIds, template, params, "ORDER", orderId, idempotencyKey);
            } catch (RuntimeException ex) {
                // 通知失败落补偿单同键重试，不回滚医嘱状态。
                if (compensationEnqueuer != null) {
                    compensationEnqueuer.enqueueNotification(
                            userIds, template, params, "ORDER", orderId, idempotencyKey);
                }
                throw ex;
            }
        } catch (RuntimeException ex) {
            log.warn("医嘱通知失败，医嘱状态已保存: orderId={}, {}", orderId, ex.getMessage());
        }
    }
    void touchOrder(InpatientOrderEntity order) {
        PersistenceFailures.update(() -> orderMapper.updateById(order), DUPLICATE_ORDER);
    }
    void touchItem(OrderItemEntity item) {
        PersistenceFailures.update(() -> itemMapper.updateById(item), DUPLICATE_ITEM);
    }
}
