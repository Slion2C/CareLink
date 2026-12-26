package com.carelink.inpatient.application.demo;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 本地演示虚拟联调接口的应用层请求/响应 DTO，字段与原 Controller 记录 100% 一致。
 */
public final class DemoMockSandboxModels {

    private DemoMockSandboxModels() {
    }

    public record SimulateArrivalCommand(
            String doctorId,
            String departmentId,
            String patientId,
            LocalDate visitDate,
            Boolean autoCheckIn
    ) {
    }

    public record CompleteVisitCommand(String doctorId) {
    }

    public record ExamCompleteCommand(
            String examResult,
            String resultFileId,
            String equipmentId,
            String assignReason,
            String finishTime,
            String executorDoctorId
    ) {
    }

    public record PharmacyEventCommand(
            String pharmacyStatus,
            String returnReason,
            JsonNode shortages,
            String payStatus,
            String payOrderNo,
            String reviewResult,
            String reviewRemark
    ) {
    }

    public record PayOrderStatusDto(
            String payOrderNo,
            String bizType,
            String bizOrderNo,
            String patientId,
            BigDecimal amount,
            BigDecimal paidAmount,
            BigDecimal refundedAmount,
            String status,
            OffsetDateTime paidAt,
            String transactionNo,
            String refundNo
    ) {
    }

    public record MockScenarioView(
            List<QueueScenario> outpatientQueue,
            List<PatientHint> patientHints,
            List<QuickExam> quickExams,
            List<QuickDrug> quickDrugs
    ) {
    }

    public record QueueScenario(
            String registrationId,
            String patientId,
            String doctorId,
            String departmentId,
            String visitDate,
            Integer queueNo,
            String status,
            String allergyStatus,
            String allergyLabel
    ) {
    }

    public record PatientHint(String patientId, String allergyStatus, String label) {
    }

    public record QuickExam(String id, String name, String examType) {
    }

    public record QuickDrug(String id, String name) {
    }
}
