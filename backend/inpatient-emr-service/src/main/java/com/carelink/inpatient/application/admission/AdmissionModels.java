package com.carelink.inpatient.application.admission;

import com.carelink.inpatient.application.bed.BedModels;
import com.carelink.inpatient.application.doctor.DoctorModels;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 模块 A 的请求与视图。字段对齐交接文档 4.5.2，并带回整数 version。
 */
public final class AdmissionModels {

    private AdmissionModels() {
    }

    public record CreateApplicationCommand(
            String patientId,
            String sourceVisitId,
            String sourceType,
            String targetDepartmentId,
            String preliminaryDiagnosisCode,
            String preliminaryDiagnosisName,
            String admissionReason,
            String priority,
            String expectedCareLevelId,
            String preferredRoomTypeId,
            Boolean isolationRequired,
            String isolationType,
            Boolean greenChannel,
            Boolean missingInfoFlag,
            String severity,
            String insuranceType,
            Boolean insuranceOverridden,
            String applicantDepartmentId,
            String sourceRegistrationId
    ) {
    }

    public record VersionedActionCommand(Long version, String comment) {
    }

    public record AcceptApplicationCommand(
            String targetWardId,
            String preferredBedId,
            String triageNote,
            Boolean reserveBed,
            String attendingDoctorId,
            String bedRecommendationId,
            String doctorRecommendationId,
            String residentDoctorId,
            String residentDoctorRecommendationId
    ) {
        /** 兼容旧调用：不启用预留床位/医生指派新行为。 */
        public AcceptApplicationCommand(String targetWardId, String preferredBedId, String triageNote) {
            this(targetWardId, preferredBedId, triageNote, null, null, null, null, null, null);
        }

        /** 兼容只指派主治的旧调用；住院医师由接收流程默认本科室候选补齐。 */
        public AcceptApplicationCommand(
                String targetWardId,
                String preferredBedId,
                String triageNote,
                Boolean reserveBed,
                String attendingDoctorId,
                String bedRecommendationId,
                String doctorRecommendationId
        ) {
            this(targetWardId, preferredBedId, triageNote, reserveBed, attendingDoctorId,
                    bedRecommendationId, doctorRecommendationId, null, null);
        }
    }

    public record PlacementRecommendationRequest(
            String specialtyCode,
            Boolean preferCostEfficient,
            Boolean includeWorkload,
            String roomTypePreferenceId
    ) {
    }

    public record TemporaryBedOptions(boolean allowed, boolean overLimitRequiresChief) {
    }

    public record PlacementRecommendation(
            String applicationId,
            String bedRecommendationId,
            String doctorRecommendationId,
            String engine,
            List<BedModels.BedCandidate> bedCandidates,
            List<DoctorModels.DoctorCandidate> doctorCandidates,
            boolean bedFull,
            TemporaryBedOptions temporaryBedOptions,
            OffsetDateTime expiresAt,
            OffsetDateTime generatedAt,
            String residentDoctorRecommendationId,
            List<DoctorModels.DoctorCandidate> residentDoctorCandidates
    ) {
        /** 兼容旧构造：无住院医师候选时为空列表。 */
        public PlacementRecommendation(
                String applicationId,
                String bedRecommendationId,
                String doctorRecommendationId,
                String engine,
                List<BedModels.BedCandidate> bedCandidates,
                List<DoctorModels.DoctorCandidate> doctorCandidates,
                boolean bedFull,
                TemporaryBedOptions temporaryBedOptions,
                OffsetDateTime expiresAt,
                OffsetDateTime generatedAt
        ) {
            this(applicationId, bedRecommendationId, doctorRecommendationId, engine, bedCandidates,
                    doctorCandidates, bedFull, temporaryBedOptions, expiresAt, generatedAt, null, List.of());
        }
    }

    public record ReasonCommand(String reason, Long version, String expectedStatus) {
    }

    public record AdmissionApplicationView(
            String applicationId,
            String applyNo,
            String patientId,
            String sourceVisitId,
            String sourceType,
            String applicantDoctorId,
            String applicantDepartmentId,
            String targetDepartmentId,
            String preliminaryDiagnosisCode,
            String preliminaryDiagnosisName,
            String admissionReason,
            String priority,
            String expectedCareLevelId,
            String preferredRoomTypeId,
            boolean isolationRequired,
            String isolationType,
            boolean greenChannel,
            boolean missingInfoFlag,
            String severity,
            String insuranceType,
            boolean insuranceOverridden,
            String status,
            String currentEncounterId,
            OffsetDateTime submittedAt,
            OffsetDateTime acceptedAt,
            String acceptedBy,
            String rejectReason,
            OffsetDateTime rejectedAt,
            String cancelReason,
            OffsetDateTime cancelledAt,
            String sourceRegistrationId,
            int version,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            // 展示名称（沈组本地增量字段，查不到为 null，前端以编号副行兜底）
            String patientName,
            String applicantDoctorName,
            String targetDepartmentName,
            String expectedCareLevelName,
            String preferredRoomTypeName
    ) {
    }

    public record AdmissionAcceptResult(
            String applicationId,
            String applyNo,
            String status,
            String inpatientNo,
            String encounterId,
            String encounterStatus,
            String wardId,
            String roomId,
            String bedId,
            String bedAssignmentId,
            String attendingDoctorId,
            String doctorAssignmentId,
            String residentDoctorId,
            String residentAssignmentId
    ) {
        /** 兼容旧构造调用（旧 accept 路径无预留/指派结果，字段为 null）。 */
        public AdmissionAcceptResult(
                String applicationId,
                String applyNo,
                String status,
                String inpatientNo,
                String encounterId,
                String encounterStatus
        ) {
            this(applicationId, applyNo, status, inpatientNo, encounterId, encounterStatus,
                    null, null, null, null, null, null, null, null);
        }

        /** 兼容只回主治指派结果的旧构造。 */
        public AdmissionAcceptResult(
                String applicationId,
                String applyNo,
                String status,
                String inpatientNo,
                String encounterId,
                String encounterStatus,
                String wardId,
                String roomId,
                String bedId,
                String bedAssignmentId,
                String attendingDoctorId,
                String doctorAssignmentId
        ) {
            this(applicationId, applyNo, status, inpatientNo, encounterId, encounterStatus,
                    wardId, roomId, bedId, bedAssignmentId, attendingDoctorId, doctorAssignmentId, null, null);
        }
    }
}
