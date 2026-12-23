package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.emr.EmrModels.SectionInput;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 检查/处方开立后，把处置汇总进门诊病历草稿的“处理计划”章节，
 * 医生在签名归档前确认完整病历。已签名病历不回写，避免破坏签名不可变性。
 */
@Service
public class TreatmentPlanSyncService {

    private final EmrRecordMapper recordMapper;
    private final EmrRecordVersionMapper versionMapper;
    private final ObjectMapper objectMapper;

    public TreatmentPlanSyncService(
            EmrRecordMapper recordMapper,
            EmrRecordVersionMapper versionMapper,
            ObjectMapper objectMapper
    ) {
        this.recordMapper = recordMapper;
        this.versionMapper = versionMapper;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void appendToDraft(long registrationId, String line, long actorId) {
        if (line == null || line.isBlank()) {
            return;
        }
        EmrRecordEntity record = recordMapper.selectOne(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRegistrationId, registrationId)
                .eq(EmrRecordEntity::getEmrCategory, EmrRules.OUTPATIENT)
                .eq(EmrRecordEntity::getStatus, EmrRules.DRAFT)
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT 1"));
        if (record == null || record.getCurrentVersionId() == null) {
            return;
        }
        EmrRecordVersionEntity current = versionMapper.selectById(record.getCurrentVersionId());
        if (current == null) {
            return;
        }
        List<SectionInput> next = new ArrayList<>();
        boolean found = false;
        for (EmrDocuments.Section section : EmrDocuments.read(objectMapper, current.getContentJson())) {
            String content = section.content() == null ? "" : section.content();
            if ("treatmentPlan".equals(section.code())) {
                found = true;
                if (!content.contains(line)) {
                    content = content.isBlank() ? line : content + "\n" + line;
                }
            }
            next.add(new SectionInput(section.code(), section.title(), content, section.fields()));
        }
        if (!found) {
            next.add(new SectionInput("treatmentPlan", "处理计划", line, null));
        }
        EmrDocuments.Stored stored = EmrDocuments.store(objectMapper, next, current.getContentJson());
        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(current.getVersionNo() + 1);
        version.setContentJson(stored.json());
        version.setPlainText(stored.plain());
        version.setContentHash(stored.hash());
        version.setSource(EmrRules.MANUAL_EDIT);
        version.setChangeReason("检查/处方处置同步至处理计划，待医生签名确认");
        version.setBasedOnVersionId(current.getId());
        version.setVersionStatus(EmrRules.DRAFT);
        version.setDiffSegmentsJson(stored.diffJson());
        version.setCreatedBy(actorId);
        versionMapper.insert(version);
        record.setCurrentVersionId(version.getId());
        record.setUpdatedBy(actorId);
        recordMapper.updateById(record);
    }
}
