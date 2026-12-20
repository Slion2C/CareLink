package com.carelink.inpatient.application.nursing;

import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask;
import com.carelink.inpatient.application.nursing.NursingModels.NurseWorkload;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.NurseWorkloadDailyEntity;
import com.fasterxml.jackson.databind.ObjectMapper;

final class NursingViews {

    private NursingViews() {
    }

    static ExecutionTask task(ExecutionTaskEntity entity, String nurseName, ObjectMapper objectMapper) {
        return new ExecutionTask(
                NursingRules.text(entity.getId()),
                NursingRules.text(entity.getPlanId()),
                NursingRules.text(entity.getEncounterId()),
                NursingRules.text(entity.getWardId()),
                entity.getTaskType(),
                entity.getTitle(),
                entity.getDescription(),
                NursingRules.text(entity.getAssignedNurseId()),
                nurseName,
                entity.getShiftCode(),
                NursingRules.offset(entity.getPlannedAt()),
                entity.getStatus(),
                NursingRules.on(entity.getHighRisk()),
                NursingRules.text(entity.getDoubleCheckBy()),
                NursingRules.offset(entity.getDoubleCheckAt()),
                entity.getPoints(),
                NursingRules.offset(entity.getStartedAt()),
                NursingRules.offset(entity.getExecutedAt()),
                entity.getExecutionNote(),
                ConfigJson.read(objectMapper, entity.getResultJson()),
                entity.getSkipReason(),
                entity.getVersion() == null ? 0 : entity.getVersion()
        );
    }

    static NurseWorkload workload(NurseWorkloadDailyEntity entity, String nurseName) {
        return new NurseWorkload(
                NursingRules.text(entity.getWardId()),
                NursingRules.text(entity.getNurseId()),
                nurseName,
                entity.getStatDate(),
                entity.getShiftCode(),
                entity.getTaskTotal() == null ? 0 : entity.getTaskTotal(),
                entity.getTaskCompleted() == null ? 0 : entity.getTaskCompleted(),
                entity.getTaskSkipped() == null ? 0 : entity.getTaskSkipped(),
                entity.getTaskPending() == null ? 0 : entity.getTaskPending(),
                entity.getWorkloadPoints(),
                NursingRules.offset(entity.getGeneratedAt())
        );
    }
}
