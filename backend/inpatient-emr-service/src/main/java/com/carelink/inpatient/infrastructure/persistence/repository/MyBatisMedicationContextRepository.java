package com.carelink.inpatient.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.port.MedicationContextPort;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExamRequestEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientOrderEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.OrderItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PrescriptionItemEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExamRequestMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.OrderItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PrescriptionMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 基于 MyBatis-Plus 的只读处方与用药医嘱上下文仓储。
 */
@Repository
public class MyBatisMedicationContextRepository implements MedicationContextPort {

    private static final Set<String> EXCLUDED_PRESCRIPTION_STATUSES = Set.of("CANCELLED", "VOID", "RETURNED");
    private static final Set<String> EXCLUDED_ORDER_STATUSES = Set.of("DRAFT", "CANCELLED", "RETURNED", "VOID");
    private static final Set<String> EXCLUDED_ORDER_ITEM_STATUSES = Set.of("CANCELLED", "VOID");
    private static final Set<String> EXCLUDED_EXAM_STATES = Set.of("CANCELLED", "ALL_CANCELLED", "VOID");
    private static final Set<String> DRUG_ITEM_TYPES = Set.of("DRUG", "MEDICATION");

    private final PrescriptionMapper prescriptionMapper;
    private final PrescriptionItemMapper prescriptionItemMapper;
    private final InpatientOrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final ExamOrderMapper examOrderMapper;
    private final ExamRequestMapper examRequestMapper;

    public MyBatisMedicationContextRepository(
            PrescriptionMapper prescriptionMapper,
            PrescriptionItemMapper prescriptionItemMapper,
            InpatientOrderMapper orderMapper,
            OrderItemMapper orderItemMapper,
            ExamOrderMapper examOrderMapper,
            ExamRequestMapper examRequestMapper
    ) {
        this.prescriptionMapper = prescriptionMapper;
        this.prescriptionItemMapper = prescriptionItemMapper;
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.examOrderMapper = examOrderMapper;
        this.examRequestMapper = examRequestMapper;
    }

    @Override
    public List<OutpatientPrescriptionSnapshot> findOutpatientPrescriptions(Long registrationId, Long patientId, int limit) {
        if ((registrationId == null && patientId == null) || limit <= 0) {
            return List.of();
        }
        List<PrescriptionEntity> headers = new ArrayList<>();
        if (registrationId != null) {
            headers.addAll(prescriptionMapper.selectList(new LambdaQueryWrapper<PrescriptionEntity>()
                    .eq(PrescriptionEntity::getRegistrationId, registrationId)
                    .orderByDesc(PrescriptionEntity::getCreatedAt)
                    .orderByDesc(PrescriptionEntity::getId)));
        }
        if (headers.isEmpty() && patientId != null) {
            headers.addAll(prescriptionMapper.selectList(new LambdaQueryWrapper<PrescriptionEntity>()
                    .eq(PrescriptionEntity::getPatientId, patientId)
                    .orderByDesc(PrescriptionEntity::getCreatedAt)
                    .orderByDesc(PrescriptionEntity::getId)));
        }
        List<PrescriptionEntity> validHeaders = headers.stream()
                .filter(p -> !isExcluded(p.getPharmacyStatus(), EXCLUDED_PRESCRIPTION_STATUSES))
                .limit(limit)
                .toList();
        if (validHeaders.isEmpty()) {
            return List.of();
        }
        List<Long> ids = validHeaders.stream().map(PrescriptionEntity::getId).toList();
        Map<Long, List<DrugLine>> itemsByPrescription = new LinkedHashMap<>();
        for (PrescriptionItemEntity item : prescriptionItemMapper.selectList(new LambdaQueryWrapper<PrescriptionItemEntity>()
                .in(PrescriptionItemEntity::getPrescriptionId, ids)
                .orderByAsc(PrescriptionItemEntity::getId))) {
            itemsByPrescription.computeIfAbsent(item.getPrescriptionId(), ignored -> new ArrayList<>())
                    .add(new DrugLine(
                            safe(item.getDrugName()),
                            safe(item.getDrugUsage()),
                            formatQuantity(item.getDrugNumber(), null)));
        }
        List<OutpatientPrescriptionSnapshot> result = new ArrayList<>();
        for (PrescriptionEntity header : validHeaders) {
            List<DrugLine> lines = itemsByPrescription.getOrDefault(header.getId(), List.of());
            if (!lines.isEmpty()) {
                result.add(new OutpatientPrescriptionSnapshot(
                        header.getId(),
                        safe(header.getPrescriptionNo()),
                        safe(header.getDiagnosis()),
                        safe(header.getPharmacyStatus()),
                        List.copyOf(lines)));
            }
        }
        return List.copyOf(result);
    }

    @Override
    public List<InpatientMedicationOrderSnapshot> findInpatientMedicationOrders(Long encounterId, int limit) {
        if (encounterId == null || limit <= 0) {
            return List.of();
        }
        List<InpatientOrderEntity> orders = orderMapper.selectList(new LambdaQueryWrapper<InpatientOrderEntity>()
                .eq(InpatientOrderEntity::getEncounterId, encounterId)
                .orderByDesc(InpatientOrderEntity::getCreatedAt)
                .orderByDesc(InpatientOrderEntity::getId));
        List<InpatientOrderEntity> validOrders = orders.stream()
                .filter(o -> !isExcluded(o.getStatus(), EXCLUDED_ORDER_STATUSES))
                .sorted((a, b) -> Integer.compare(orderPriority(a.getStatus()), orderPriority(b.getStatus())))
                .limit(limit)
                .toList();
        if (validOrders.isEmpty()) {
            return List.of();
        }
        List<Long> orderIds = validOrders.stream().map(InpatientOrderEntity::getId).toList();
        Map<Long, List<OrderDrugLine>> itemsByOrder = new LinkedHashMap<>();
        for (OrderItemEntity item : orderItemMapper.selectList(new LambdaQueryWrapper<OrderItemEntity>()
                .in(OrderItemEntity::getOrderId, orderIds)
                .orderByAsc(OrderItemEntity::getId))) {
            if (isExcluded(item.getStatus(), EXCLUDED_ORDER_ITEM_STATUSES)) {
                continue;
            }
            if (!isDrugItem(item.getItemType())) {
                continue;
            }
            itemsByOrder.computeIfAbsent(item.getOrderId(), ignored -> new ArrayList<>())
                    .add(new OrderDrugLine(
                            safe(item.getItemName()),
                            formatDosage(item.getDosage(), item.getDosageUnit(), item.getQuantity(), item.getUnit()),
                            safe(item.getRouteCode()),
                            safe(item.getFrequencyCode()),
                            item.getDurationDays()));
        }
        List<InpatientMedicationOrderSnapshot> result = new ArrayList<>();
        for (InpatientOrderEntity order : validOrders) {
            List<OrderDrugLine> lines = itemsByOrder.getOrDefault(order.getId(), List.of());
            if (!lines.isEmpty()) {
                result.add(new InpatientMedicationOrderSnapshot(
                        order.getId(),
                        safe(order.getOrderNo()),
                        safe(order.getOrderType()),
                        safe(order.getStatus()),
                        List.copyOf(lines)));
            }
        }
        return List.copyOf(result);
    }

    @Override
    public List<OutpatientExamSnapshot> findOutpatientExams(Long registrationId, int limit) {
        if (registrationId == null || limit <= 0) {
            return List.of();
        }
        List<ExamOrderEntity> orders = examOrderMapper.selectList(new LambdaQueryWrapper<ExamOrderEntity>()
                .eq(ExamOrderEntity::getRegistrationId, registrationId)
                .orderByDesc(ExamOrderEntity::getCreatedAt)
                .orderByDesc(ExamOrderEntity::getId));
        List<ExamOrderEntity> validOrders = orders.stream()
                .filter(o -> !isExcluded(o.getCancelState(), EXCLUDED_EXAM_STATES))
                .limit(limit)
                .toList();
        if (validOrders.isEmpty()) {
            return List.of();
        }
        List<Long> orderIds = validOrders.stream().map(ExamOrderEntity::getId).toList();
        Map<Long, List<ExamLine>> itemsByOrder = new LinkedHashMap<>();
        for (ExamRequestEntity req : examRequestMapper.selectList(new LambdaQueryWrapper<ExamRequestEntity>()
                .in(ExamRequestEntity::getExamOrderId, orderIds)
                .orderByAsc(ExamRequestEntity::getId))) {
            if (isExcluded(req.getExamState(), EXCLUDED_EXAM_STATES)) {
                continue;
            }
            itemsByOrder.computeIfAbsent(req.getExamOrderId(), ignored -> new ArrayList<>())
                    .add(new ExamLine(
                            safe(req.getItemName()),
                            safe(req.getExamType()),
                            safe(req.getExamState()),
                            safe(req.getExamResult())));
        }
        List<OutpatientExamSnapshot> result = new ArrayList<>();
        for (ExamOrderEntity order : validOrders) {
            List<ExamLine> lines = itemsByOrder.getOrDefault(order.getId(), List.of());
            if (!lines.isEmpty()) {
                result.add(new OutpatientExamSnapshot(
                        order.getId(),
                        safe(order.getExamOrderNo()),
                        safe(order.getClinicalDiagnosis()),
                        List.copyOf(lines)));
            }
        }
        return List.copyOf(result);
    }

    private static int orderPriority(String status) {
        if ("ACTIVE".equalsIgnoreCase(status)) {
            return 0;
        }
        if ("PENDING_VERIFY".equalsIgnoreCase(status)) {
            return 1;
        }
        return 2;
    }

    private static boolean isExcluded(String status, Set<String> excluded) {
        return status != null && excluded.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private static boolean isDrugItem(String itemType) {
        return itemType != null && DRUG_ITEM_TYPES.contains(itemType.trim().toUpperCase(Locale.ROOT));
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String formatQuantity(BigDecimal qty, String unit) {
        if (qty == null) {
            return "";
        }
        String text = qty.stripTrailingZeros().toPlainString();
        return unit == null || unit.isBlank() ? text : text + unit.trim();
    }

    private static String formatDosage(String dosage, String dosageUnit, BigDecimal qty, String unit) {
        if (dosage != null && !dosage.isBlank()) {
            String base = dosage.trim();
            return dosageUnit == null || dosageUnit.isBlank() ? base : base + dosageUnit.trim();
        }
        return formatQuantity(qty, unit);
    }
}
