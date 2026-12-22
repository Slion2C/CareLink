package com.carelink.inpatient.application.allergy;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyProfileEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PatientAllergyEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyProfileMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientAllergyMapper;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 沈组本地过敏史主域读取入口（S8/S9），供 PatientPort 本地桩与联合适配器复用。
 * 无档案返回 null，由调用方按契约回退或显式返回 UNKNOWN，绝不冒充 NONE_KNOWN。
 */
@Service
public class LocalAllergyLookup {

    private final AllergyProfileMapper profileMapper;
    private final PatientAllergyMapper allergyMapper;

    public LocalAllergyLookup(AllergyProfileMapper profileMapper, PatientAllergyMapper allergyMapper) {
        this.profileMapper = profileMapper;
        this.allergyMapper = allergyMapper;
    }

    public PatientPort.AllergyProfile lookup(String patientId) {
        Long pid = parsePatientId(patientId);
        if (pid == null) {
            return null;
        }
        AllergyProfileEntity profile = profileMapper.selectById(pid);
        if (profile == null) {
            return null;
        }
        return new PatientPort.AllergyProfile(profile.getAllergyStatus(), itemsOf(pid));
    }

    public List<PatientPort.AllergyItem> itemsOf(long patientId) {
        return allergyMapper.selectList(new LambdaQueryWrapper<PatientAllergyEntity>()
                        .eq(PatientAllergyEntity::getPatientId, patientId)
                        .in(PatientAllergyEntity::getStatus, "CONFIRMED", "PENDING")
                        .orderByAsc(PatientAllergyEntity::getId))
                .stream()
                .map(row -> new PatientPort.AllergyItem(
                        Long.toString(row.getId()),
                        row.getAllergyType(),
                        row.getAllergenName(),
                        row.getReaction(),
                        row.getSeverity(),
                        row.getSourceType(),
                        row.getStatus()
                ))
                .toList();
    }

    private static Long parsePatientId(String patientId) {
        if (patientId == null || patientId.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(patientId.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
