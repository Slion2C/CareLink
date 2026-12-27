package com.carelink.inpatient.application.port;

import java.util.List;

/**
 * AI 病历生成专用的只读处方与用药医嘱上下文端口。
 *
 * <p>通过 application.port 隔离 persistence Mapper，使 AI 生成链路可以同时汇聚
 * 门诊处方（prescription / prescription_item）与住院有效用药医嘱（inpatient_order / order_item），
 * 且不增加 application 对持久化层的直连依赖。
 */
public interface MedicationContextPort {

    List<OutpatientPrescriptionSnapshot> findOutpatientPrescriptions(Long registrationId, Long patientId, int limit);

    List<InpatientMedicationOrderSnapshot> findInpatientMedicationOrders(Long encounterId, int limit);

    List<OutpatientExamSnapshot> findOutpatientExams(Long registrationId, int limit);

    record OutpatientExamSnapshot(
            Long examOrderId,
            String examOrderNo,
            String clinicalDiagnosis,
            List<ExamLine> items
    ) {
    }

    record ExamLine(
            String itemName,
            String examType,
            String examState,
            String examResult
    ) {
    }

    record OutpatientPrescriptionSnapshot(
            Long prescriptionId,
            String prescriptionNo,
            String diagnosis,
            String pharmacyStatus,
            List<DrugLine> items
    ) {
    }

    record DrugLine(
            String drugName,
            String usage,
            String quantityText
    ) {
    }

    record InpatientMedicationOrderSnapshot(
            Long orderId,
            String orderNo,
            String orderType,
            String status,
            List<OrderDrugLine> items
    ) {
    }

    record OrderDrugLine(
            String itemName,
            String dosageText,
            String routeCode,
            String frequencyCode,
            Integer durationDays
    ) {
    }
}
