package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrSignatureEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;

/**
 * 演示病历种子造数辅助：历史门诊病历与住院演示病历幂等造数，由 DemoMockScenarioRunner 构造器组装。
 */
class DemoMockEmrSeedHelper {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long DEMO_ACTOR_ID = 3001L;

    private final ObjectMapper objectMapper;
    private final EmrRecordMapper emrRecordMapper;
    private final EmrRecordVersionMapper emrRecordVersionMapper;
    private final EmrSignatureMapper emrSignatureMapper;
    private final EmrTemplateMapper emrTemplateMapper;

    DemoMockEmrSeedHelper(
            ObjectMapper objectMapper,
            EmrRecordMapper emrRecordMapper,
            EmrRecordVersionMapper emrRecordVersionMapper,
            EmrSignatureMapper emrSignatureMapper,
            EmrTemplateMapper emrTemplateMapper
    ) {
        this.objectMapper = objectMapper;
        this.emrRecordMapper = emrRecordMapper;
        this.emrRecordVersionMapper = emrRecordVersionMapper;
        this.emrSignatureMapper = emrSignatureMapper;
        this.emrTemplateMapper = emrTemplateMapper;
    }

    void seedDemoHistoricalEmrRecords() {
        seedHistoricalRecord(
                1101, "EMR-DEMO-HIST-10001-0",
                10001L,
                59000L,
                "OUTPATIENT_INITIAL",
                "TPL_OUTPATIENT_INITIAL",
                "门诊复诊病历（腹腔镜阑尾切除术后）",
                LocalDate.of(2021, 5, 10),
                List.of(
                        new DemoSection("pastHistory", "既往史",
                                "2021年行腹腔镜阑尾切除术，术后恢复良好，无术后并发症。"),
                        new DemoSection("diagnosis", "初步诊断", "腹腔镜阑尾切除术后复诊")
                )
        );
        seedHistoricalRecord(
                1102, "EMR-DEMO-HIST-10001-1",
                10001L,
                59001L,
                "OUTPATIENT_FOLLOWUP",
                "TPL_OUTPATIENT_FOLLOWUP",
                "门诊复诊病历（高血压与阑尾切除术后）",
                LocalDate.of(2024, 3, 18),
                List.of(
                        new DemoSection("pastHistory", "既往史",
                                "既往高血压3级病史5年，规律口服氨氯地平5mg qd；2021年行腹腔镜阑尾切除术，术后恢复良好。"),
                        new DemoSection("diagnosis", "初步诊断", "原发性高血压3级")
                )
        );
        seedHistoricalRecord(
                1103, "EMR-DEMO-HIST-10001-2",
                10001L,
                59002L,
                "OUTPATIENT_INITIAL",
                "TPL_OUTPATIENT_INITIAL",
                "门诊初诊病历（2型糖尿病）",
                LocalDate.of(2026, 8, 15),
                List.of(
                        new DemoSection("pastHistory", "既往史",
                                "既往2型糖尿病病史2年，口服二甲双胍控制血糖，无传染病史及输血史。"),
                        new DemoSection("diagnosis", "初步诊断", "2型糖尿病")
                )
        );
        seedHistoricalRecord(
                1104, "EMR-DEMO-HIST-10001-3",
                10001L,
                59003L,
                "OUTPATIENT_FOLLOWUP",
                "TPL_OUTPATIENT_FOLLOWUP",
                "门诊复诊病历（胸闷伴血压波动）",
                LocalDate.of(2026, 11, 28),
                List.of(
                        new DemoSection("chiefComplaint", "主诉", "胸前区闷胀伴血压波动2周。"),
                        new DemoSection("presentIllness", "现病史",
                                "患者2周前无明显诱因出现胸闷，伴血压波动，家庭自测血压最高165/98mmHg。"),
                        new DemoSection("pastHistory", "既往史",
                                "既往高血压3级病史，规律口服氨氯地平5mg qd；2021年行腹腔镜阑尾切除术；2型糖尿病病史，口服二甲双胍控制血糖。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 36.5 ℃，脉搏 78 次/分，血压 158/94 mmHg，双肺呼吸音清。"),
                        new DemoSection("diagnosis", "初步诊断", "高血压3级（血压波动）；2型糖尿病；胸闷待查。"),
                        new DemoSection("treatmentPlan", "处理计划",
                                "调整氨氯地平方案，完善心电图及血脂检查，2周后门诊随访血压。")
                )
        );
        seedHistoricalRecord(
                1105, "EMR-DEMO-HIST-10005-1",
                10005L,
                59005L,
                "OUTPATIENT_INITIAL",
                "TPL_OUTPATIENT_INITIAL",
                "门诊初诊病历（支气管哮喘）",
                LocalDate.of(2026, 9, 20),
                List.of(
                        new DemoSection("pastHistory", "既往史",
                                "既往支气管哮喘病史4年，季节性发作，无手术及外伤史。"),
                        new DemoSection("diagnosis", "初步诊断", "支气管哮喘")
                )
        );
    }

    void seedDemoInpatientEmrRecords(InpatientEncounterEntity encounter, LocalDate today) {
        seedInpatientRecord(
                encounter.getId(),
                1201, "EMR-DEMO-INP-10001-ADM",
                "ADMISSION",
                "TPL_ADMISSION",
                "入院记录（社区获得性肺炎）",
                today.minusDays(2),
                1,
                "SIGNED",
                "SIGNED",
                "ON_TIME",
                true,
                List.of(
                        new DemoSection("chiefComplaint", "主诉", "咳嗽、咳痰伴发热 3 天。"),
                        new DemoSection("presentIllness", "现病史",
                                "患者 3 天前受凉后出现咳嗽、咳黄痰，伴发热，最高体温 38.6℃，无胸痛及呼吸困难。"),
                        new DemoSection("pastHistory", "既往史",
                                "既往体健，否认高血压、糖尿病及药物过敏史。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 38.2℃，脉搏 92 次/分，血压 126/78 mmHg，右下肺可闻及湿啰音。"),
                        new DemoSection("diagnosis", "初步诊断", "社区获得性肺炎（右下肺）"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "完善血常规、CRP、胸部 CT 检查；予抗感染、止咳化痰对症治疗。")
                )
        );
        seedInpatientRecord(
                encounter.getId(),
                1202, "EMR-DEMO-INP-10001-FIRST",
                "FIRST_COURSE",
                "TPL_FIRST_COURSE",
                "首次病程记录",
                today.minusDays(2),
                1,
                "DRAFT",
                "RESIDENT_DRAFT",
                null,
                false,
                List.of(
                        new DemoSection("chiefComplaint", "病例特点",
                                "中年男性，急性起病，咳嗽咳痰伴发热 3 天，右下肺湿啰音。"),
                        new DemoSection("diagnosis", "初步诊断", "社区获得性肺炎（右下肺）"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "完善感染指标及影像学检查，经验性抗感染治疗，观察体温及呼吸情况。")
                )
        );
        seedInpatientRecord(
                encounter.getId(),
                1203, "EMR-DEMO-INP-10001-ROUND",
                "DAILY_COURSE",
                "TPL_FIRST_COURSE",
                "日常病程记录（入院第3天）",
                today,
                2,
                "DRAFT",
                "RESIDENT_DRAFT",
                null,
                false,
                List.of(
                        new DemoSection("chiefComplaint", "病情变化",
                                "入院第 3 天，患者咳嗽较前减轻，体温降至 37.4℃，精神食欲改善。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 37.4℃，脉搏 84 次/分，血压 122/76 mmHg，右下肺湿啰音较前减少。"),
                        new DemoSection("diagnosis", "目前诊断", "社区获得性肺炎（右下肺）"),
                        new DemoSection("treatmentPlan", "处理计划",
                                "继续当前抗感染方案，明日复查血常规及 CRP。")
                )
        );
    }

    void seedHistoricalRecord(
            int sequence,
            String legacyRecordNo,
            long patientId,
            long registrationId,
            String recordType,
            String templateCode,
            String title,
            LocalDate recordDate,
            List<DemoSection> contentSections
    ) {
        // 历史病历为固定历史日期，存在即跳过（不随 today 刷新）；
        // 旧 DEMO 编号行命中时先把病历号迁移为真实格式再跳过。
        String recordNo = DemoSeedNumbers.emrNo(recordDate, sequence);
        EmrRecordEntity existing = findSeedRecord(sequence, legacyRecordNo);
        if (existing != null) {
            if (!recordNo.equals(existing.getRecordNo())) {
                emrRecordMapper.update(null, new LambdaUpdateWrapper<EmrRecordEntity>()
                        .eq(EmrRecordEntity::getId, existing.getId())
                        .set(EmrRecordEntity::getRecordNo, recordNo));
            }
            ensureSeedSignature(existing.getId(), existing.getSignedAt());
            return;
        }
        EmrTemplateEntity template = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, templateCode)
                .orderByDesc(EmrTemplateEntity::getId)
                .last("LIMIT 1"));
        long templateId = template == null || template.getId() == null ? 0L : template.getId();
        String templateVersion = template == null || template.getTemplateVersion() == null
                ? "1.0" : template.getTemplateVersion();

        ObjectNode content = objectMapper.createObjectNode();
        ArrayNode sections = content.putArray("sections");
        StringBuilder plainBuilder = new StringBuilder();
        for (DemoSection section : contentSections) {
            sections.addObject()
                    .put("code", section.code())
                    .put("title", section.title())
                    .put("content", section.content());
            if (!plainBuilder.isEmpty()) {
                plainBuilder.append('\n');
            }
            plainBuilder.append(section.title()).append("：").append(section.content());
        }
        String contentJson = writeContentJson(content);
        String plainText = plainBuilder.toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        EmrRecordEntity record = new EmrRecordEntity();
        record.setVersion(0);
        record.setRecordNo(recordNo);
        record.setEncounterId(null);
        record.setPatientId(patientId);
        record.setEmrCategory("OUTPATIENT");
        record.setRegistrationId(registrationId);
        record.setRecordType(recordType);
        record.setTitle(title);
        record.setRecordDate(recordDate);
        record.setRecordSeq(1);
        record.setTemplateId(templateId);
        record.setTemplateVersion(templateVersion);
        record.setAuthorDoctorId(DEMO_ACTOR_ID);
        record.setDepartmentId(1001L);
        record.setStatus("SIGNED");
        record.setCreationSource("MANUAL");
        LocalDateTime seedCreatedAt = seedRecordCreatedAt(recordType, recordDate, now);
        record.setCreatedAt(seedCreatedAt);
        record.setSignedAt(seedCreatedAt.plusMinutes(30));
        record.setSignedBy(DEMO_ACTOR_ID);
        record.setReviewStage("SIGNED");
        record.setQcStatus("ON_TIME");
        record.setCreatedBy(90003L);
        record.setUpdatedBy(90003L);
        emrRecordMapper.insert(record);

        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(1);
        version.setContentJson(contentJson);
        version.setPlainText(plainText);
        version.setContentHash(sha256Hex(contentJson));
        version.setSource("MANUAL");
        version.setVersionStatus("SIGNED");
        version.setCreatedBy(90003L);
        version.setCreatedAt(seedCreatedAt);
        emrRecordVersionMapper.insert(version);

        emrRecordMapper.update(null, new LambdaUpdateWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, record.getId())
                .set(EmrRecordEntity::getCurrentVersionId, version.getId())
                .set(EmrRecordEntity::getUpdatedAt, now));
        ensureSeedSignature(record.getId(), record.getSignedAt());
    }

    void seedInpatientRecord(
            long encounterId,
            int sequence,
            String legacyRecordNo,
            String recordType,
            String templateCode,
            String title,
            LocalDate recordDate,
            int recordSeq,
            String status,
            String reviewStage,
            String qcStatus,
            boolean signed,
            List<DemoSection> contentSections
    ) {
        String recordNo = DemoSeedNumbers.emrNo(recordDate, sequence);
        EmrRecordEntity existingRecord = findSeedRecord(sequence, legacyRecordNo);
        if (existingRecord != null) {
            // 重种时按相对 today 派生刷新日期（隔日重启不冻结、与入院日对齐），
            // 只动日期/标题/序号基线，不覆盖演示中已编辑的内容与状态。
            LocalDateTime refreshNow = LocalDateTime.now(ZoneOffset.UTC);
            LocalDateTime refreshedCreatedAt = seedRecordCreatedAt(recordType, recordDate, refreshNow);
            LambdaUpdateWrapper<EmrRecordEntity> refresh = new LambdaUpdateWrapper<EmrRecordEntity>()
                    .eq(EmrRecordEntity::getId, existingRecord.getId())
                    .set(EmrRecordEntity::getRecordNo, recordNo)
                    .set(EmrRecordEntity::getEncounterId, encounterId)
                    .set(EmrRecordEntity::getTitle, title)
                    .set(EmrRecordEntity::getRecordDate, recordDate)
                    .set(EmrRecordEntity::getRecordSeq, recordSeq)
                    .set(EmrRecordEntity::getCreatedAt, refreshedCreatedAt)
                    .set(EmrRecordEntity::getUpdatedAt, refreshNow);
            if (signed) {
                LocalDateTime refreshedSignedAt = refreshedCreatedAt.plusHours(1);
                refresh.set(EmrRecordEntity::getSignedAt,
                        refreshedSignedAt.isAfter(refreshNow) ? refreshNow : refreshedSignedAt);
            }
            emrRecordMapper.update(null, refresh);
            emrRecordVersionMapper.update(null, new LambdaUpdateWrapper<EmrRecordVersionEntity>()
                    .eq(EmrRecordVersionEntity::getRecordId, existingRecord.getId())
                    .eq(EmrRecordVersionEntity::getVersionNo, 1)
                    .set(EmrRecordVersionEntity::getCreatedAt, refreshedCreatedAt));
            if (signed) {
                LocalDateTime refreshedSignedAt = refreshedCreatedAt.plusHours(1);
                ensureSeedSignature(existingRecord.getId(),
                        refreshedSignedAt.isAfter(refreshNow) ? refreshNow : refreshedSignedAt);
            }
            return;
        }
        EmrTemplateEntity template = emrTemplateMapper.selectOne(new LambdaQueryWrapper<EmrTemplateEntity>()
                .eq(EmrTemplateEntity::getCode, templateCode)
                .orderByDesc(EmrTemplateEntity::getId)
                .last("LIMIT 1"));
        long templateId = template == null || template.getId() == null ? 0L : template.getId();
        String templateVersion = template == null || template.getTemplateVersion() == null
                ? "1.0" : template.getTemplateVersion();

        ObjectNode content = objectMapper.createObjectNode();
        ArrayNode sections = content.putArray("sections");
        StringBuilder plainBuilder = new StringBuilder();
        for (DemoSection section : contentSections) {
            sections.addObject()
                    .put("code", section.code())
                    .put("title", section.title())
                    .put("content", section.content());
            if (!plainBuilder.isEmpty()) {
                plainBuilder.append('\n');
            }
            plainBuilder.append(section.title()).append("：").append(section.content());
        }
        String contentJson = writeContentJson(content);
        String plainText = plainBuilder.toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        EmrRecordEntity record = new EmrRecordEntity();
        record.setVersion(0);
        record.setRecordNo(recordNo);
        record.setEncounterId(encounterId);
        record.setPatientId(10001L);
        record.setEmrCategory("INPATIENT");
        record.setRegistrationId(null);
        record.setRecordType(recordType);
        record.setTitle(title);
        record.setRecordDate(recordDate);
        record.setRecordSeq(recordSeq);
        record.setTemplateId(templateId);
        record.setTemplateVersion(templateVersion);
        record.setAuthorDoctorId(DEMO_ACTOR_ID);
        record.setDepartmentId(1001L);
        record.setStatus(status);
        record.setCreationSource("MANUAL");
        LocalDateTime seedCreatedAt = seedRecordCreatedAt(recordType, recordDate, now);
        record.setCreatedAt(seedCreatedAt);
        LocalDateTime seedSignedAt = seedCreatedAt.plusHours(1);
        record.setSignedAt(signed ? (seedSignedAt.isAfter(now) ? now : seedSignedAt) : null);
        record.setSignedBy(signed ? DEMO_ACTOR_ID : null);
        record.setReviewStage(reviewStage);
        record.setQcStatus(qcStatus);
        record.setCreatedBy(90003L);
        record.setUpdatedBy(90003L);
        emrRecordMapper.insert(record);

        EmrRecordVersionEntity version = new EmrRecordVersionEntity();
        version.setRecordId(record.getId());
        version.setVersionNo(1);
        version.setContentJson(contentJson);
        version.setPlainText(plainText);
        version.setContentHash(sha256Hex(contentJson));
        version.setSource("MANUAL");
        version.setVersionStatus(status);
        version.setCreatedBy(90003L);
        version.setCreatedAt(seedCreatedAt);
        emrRecordVersionMapper.insert(version);

        emrRecordMapper.update(null, new LambdaUpdateWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, record.getId())
                .set(EmrRecordEntity::getCurrentVersionId, version.getId())
                .set(EmrRecordEntity::getUpdatedAt, now));
        if (signed) {
            ensureSeedSignature(record.getId(), record.getSignedAt());
        }
    }

    void ensureSeedSignature(long recordId, LocalDateTime signedAt) {
        EmrRecordEntity record = emrRecordMapper.selectById(recordId);
        if (record == null || record.getCurrentVersionId() == null) {
            return;
        }
        EmrRecordVersionEntity version = emrRecordVersionMapper.selectById(record.getCurrentVersionId());
        if (version == null || version.getContentHash() == null) {
            return;
        }
        LocalDateTime effectiveSignedAt = signedAt != null ? signedAt
                : (record.getSignedAt() != null ? record.getSignedAt() : LocalDateTime.now(ZoneOffset.UTC));
        EmrSignatureEntity existing = emrSignatureMapper.selectOne(new LambdaQueryWrapper<EmrSignatureEntity>()
                .eq(EmrSignatureEntity::getVersionId, version.getId())
                .eq(EmrSignatureEntity::getSignerId, DEMO_ACTOR_ID)
                .eq(EmrSignatureEntity::getSignerRole, "RESIDENT")
                .last("LIMIT 1"));
        EmrSignatureEntity signature = existing == null ? new EmrSignatureEntity() : existing;
        signature.setRecordId(recordId);
        signature.setVersionId(version.getId());
        signature.setSignerId(DEMO_ACTOR_ID);
        signature.setSignerRole("RESIDENT");
        signature.setSignerName("王建军");
        signature.setSignedAt(effectiveSignedAt);
        signature.setContentHash(version.getContentHash());
        signature.setSignatureValue(sha256Hex(version.getContentHash() + "\n" + DEMO_ACTOR_ID + "\n" + effectiveSignedAt));
        signature.setAlgorithm("SHA-256");
        signature.setAttestation("医生已确认病历内容并完成签名");
        signature.setStatus("VALID");
        signature.setCreatedBy(90003L);
        signature.setCreatedAt(effectiveSignedAt);
        if (existing == null) {
            emrSignatureMapper.insert(signature);
        } else {
            emrSignatureMapper.updateById(signature);
        }
    }

    static LocalDateTime seedRecordCreatedAt(String recordType, LocalDate recordDate, LocalDateTime nowUtc) {
        int hour = switch (recordType == null ? "" : recordType) {
            case "ADMISSION" -> 9;
            case "FIRST_COURSE" -> 11;
            case "WARD_ROUND", "DAILY_COURSE" -> 15;
            case "DISCHARGE", "SUMMARY" -> 16;
            default -> 10;
        };
        LocalDateTime createdAt = recordDate.atTime(hour, 0)
                .atZone(SHANGHAI)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
        if (createdAt.isAfter(nowUtc)) {
            createdAt = nowUtc.minusMinutes(Math.max(0, 16 - hour) * 10L);
        }
        return createdAt;
    }

    EmrRecordEntity findSeedRecord(int sequence, String legacyRecordNo) {
        return emrRecordMapper.selectOne(new LambdaQueryWrapper<EmrRecordEntity>()
                .and(w -> w.apply("record_no LIKE {0}", DemoSeedNumbers.tailPattern("EMR", sequence))
                        .or().eq(EmrRecordEntity::getRecordNo, legacyRecordNo))
                .last("LIMIT 1"));
    }

    String writeContentJson(ObjectNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("JSON 内容无法保存");
        }
    }

    static String sha256Hex(String text) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
    private record DemoSection(String code, String title, String content) {
    }
}
