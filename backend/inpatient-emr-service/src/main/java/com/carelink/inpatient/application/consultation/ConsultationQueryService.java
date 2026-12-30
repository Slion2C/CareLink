package com.carelink.inpatient.application.consultation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.consultation.ConsultationModels.ConsultationView;
import com.carelink.inpatient.application.emr.EmrIds;
import com.carelink.inpatient.application.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class ConsultationQueryService {

    private final ConsultationRecordMapper consultationMapper;
    private final ConsultationAccess access;

    public ConsultationQueryService(ConsultationRecordMapper consultationMapper, ConsultationAccess access) {
        this.consultationMapper = consultationMapper;
        this.access = access;
    }

    public ConsultationView getOutpatient(String registrationId) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.ADMIN, RoleCode.QC_OFFICER);
        long registrationKey = EmrIds.parse(registrationId, "挂号单编号");
        RegistrationSummary summary = access.requireRegistration(Long.toString(registrationKey));
        access.assertOutpatientReader(actor, summary);
        return viewOf(lockRegistration(registrationKey));
    }

    public ConsultationView getInpatient(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
                RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.ADMIN, RoleCode.QC_OFFICER);
        long encounterKey = EmrIds.parse(encounterId, "住院编号");
        access.requireInpatient(actor, encounterKey);
        return viewOf(lockEncounter(encounterKey));
    }

    private ConsultationView viewOf(ConsultationRecordEntity row) {
        return row == null ? null : ConsultationRules.view(row);
    }

    private ConsultationRecordEntity lockRegistration(long registrationId) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getRegistrationId, registrationId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ConsultationRecordEntity lockEncounter(long encounterId) {
        List<ConsultationRecordEntity> rows = consultationMapper.selectList(new LambdaQueryWrapper<ConsultationRecordEntity>()
                .eq(ConsultationRecordEntity::getEncounterId, encounterId)
                .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }
}
