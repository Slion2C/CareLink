package com.carelink.inpatient.application.encounter;

import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * 模块 B 的请求与视图。Encounter 对齐接口说明书 26 个字段，另带 4 个沈组本地展示姓名字段。
 */
public final class EncounterModels {

    private EncounterModels() {
    }

    public record Encounter(
            String encounterId,
            String inpatientNo,
            String applicationId,
            String patientId,
            String status,
            String admittingDepartmentId,
            String wardId,
            String roomId,
            String bedId,
            String attendingDoctorId,
            String residentDoctorId,
            String primaryNurseId,
            String careLevelId,
            String insuranceType,
            String severity,
            String admissionType,
            String admissionDiagnosisCode,
            String admissionDiagnosisName,
            OffsetDateTime admissionTime,
            LocalDate expectedDischargeDate,
            OffsetDateTime dischargeTime,
            String replacedByEncounterId,
            String reissueReason,
            Integer version,
            OffsetDateTime createdAt,
            String sourceRegistrationId,
            // 展示姓名（沈组本地增量字段，查不到为 null，前端以编号副行兜底，不冒充姓名）
            String patientName,
            String attendingDoctorName,
            String residentDoctorName,
            String primaryNurseName
    ) {
        /** 兼容旧构造：无展示姓名。 */
        public Encounter(
                String encounterId, String inpatientNo, String applicationId, String patientId,
                String status, String admittingDepartmentId, String wardId, String roomId,
                String bedId, String attendingDoctorId, String residentDoctorId, String primaryNurseId,
                String careLevelId, String insuranceType, String severity, String admissionType,
                String admissionDiagnosisCode, String admissionDiagnosisName,
                OffsetDateTime admissionTime, LocalDate expectedDischargeDate,
                OffsetDateTime dischargeTime, String replacedByEncounterId, String reissueReason,
                Integer version, OffsetDateTime createdAt, String sourceRegistrationId
        ) {
            this(encounterId, inpatientNo, applicationId, patientId, status, admittingDepartmentId,
                    wardId, roomId, bedId, attendingDoctorId, residentDoctorId, primaryNurseId,
                    careLevelId, insuranceType, severity, admissionType, admissionDiagnosisCode,
                    admissionDiagnosisName, admissionTime, expectedDischargeDate, dischargeTime,
                    replacedByEncounterId, reissueReason, version, createdAt, sourceRegistrationId,
                    null, null, null, null);
        }

        public Encounter withDisplayNames(
                String patientName, String attendingDoctorName,
                String residentDoctorName, String primaryNurseName) {
            return new Encounter(encounterId, inpatientNo, applicationId, patientId, status,
                    admittingDepartmentId, wardId, roomId, bedId, attendingDoctorId,
                    residentDoctorId, primaryNurseId, careLevelId, insuranceType, severity,
                    admissionType, admissionDiagnosisCode, admissionDiagnosisName, admissionTime,
                    expectedDischargeDate, dischargeTime, replacedByEncounterId, reissueReason,
                    version, createdAt, sourceRegistrationId,
                    patientName, attendingDoctorName, residentDoctorName, primaryNurseName);
        }
    }

    public record AdmitEncounterRequest(
            String admissionTime,
            String attendingDoctorId,
            String residentDoctorId,
            String careLevelId,
            String bedId,
            Long version
    ) {
    }

    public record TransferEncounterRequest(
            String targetDepartmentId,
            String targetWardId,
            String targetRoomId,
            String targetBedId,
            String reason,
            Long version,
            String targetAttendingDoctorId,
            String recommendationId
    ) {
    }

    public record TimelineEvent(
            String eventId,
            String eventType,
            OffsetDateTime occurredAt,
            String title,
            String summary,
            String sourceType,
            String sourceId,
            String actorId,
            Map<String, String> payload
    ) {
    }

    public record InpatientSummary(
            String encounterId,
            String inpatientNo,
            String patientId,
            String status,
            OffsetDateTime admissionTime,
            OffsetDateTime dischargeTime,
            List<String> currentDiagnosis,
            List<String> dischargeDiagnosis,
            List<Object> orders,
            List<Object> emrRecords,
            List<TimelineEvent> timeline,
            OffsetDateTime generatedAt,
            String generatedBy,
            boolean qcRevisionNotice,
            List<Object> sourceManifest
    ) {
    }

    static Encounter toEncounter(InpatientEncounterEntity entity) {
        return new Encounter(
                text(entity.getId()),
                entity.getInpatientNo(),
                text(entity.getApplicationId()),
                text(entity.getPatientId()),
                entity.getStatus(),
                text(entity.getAdmittingDepartmentId()),
                text(entity.getWardId()),
                text(entity.getRoomId()),
                text(entity.getBedId()),
                text(entity.getAttendingDoctorId()),
                text(entity.getResidentDoctorId()),
                text(entity.getPrimaryNurseId()),
                text(entity.getCareLevelId()),
                entity.getInsuranceType(),
                entity.getSeverity(),
                entity.getAdmissionType(),
                entity.getAdmissionDiagnosisCode(),
                entity.getAdmissionDiagnosisName(),
                utc(entity.getAdmissionTime()),
                entity.getExpectedDischargeDate(),
                utc(entity.getDischargeTime()),
                text(entity.getReplacedByEncounterId()),
                entity.getReissueReason(),
                entity.getVersion(),
                utc(entity.getCreatedAt()),
                text(entity.getSourceRegistrationId())
        );
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    static OffsetDateTime utc(LocalDateTime time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }
}
