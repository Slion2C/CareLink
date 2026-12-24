package com.carelink.inpatient.application.emr;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.emr.EmrDocuments.Section;
import com.carelink.inpatient.application.emr.InternalEmrShareModels.OutpatientEmrSummaryView;
import com.carelink.inpatient.application.emr.InternalEmrShareModels.PatientEmrHistoryItem;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.ConsultationRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrArchiveEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.ConsultationRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrArchiveMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 沈组对李组开放的脱敏病历摘要：SH-EMR-02（门诊摘要）与 SH-EMR-03（历史病历摘要）。
 * 只读、不写库；严格限制 PATIENT/scope/purpose；绝不输出患者隐私字段或 storageUri。
 */
@Service
public class InternalEmrShareService {

    private static final String SCOPE_SHEN_EMR_READ = "shen.emr:read";
    private static final String SCOPE_INPATIENT_EMR_READ = "inpatient.emr:read";
    private static final Set<String> PURPOSES = Set.of("EXAM_DIAGNOSIS", "PHARMACY_REVIEW");
    private static final String OUTPATIENT = "OUTPATIENT";
    private static final String VOID = "VOID";
    private static final String ACTIVE = "ACTIVE";
    private static final String SUPERSEDED = "SUPERSEDED";
    private static final String RETURNED_QC = "RETURNED_QC";
    private static final int SUMMARY_MAX_LENGTH = 500;
    private static final int DEFAULT_HISTORY_LIMIT = 5;
    private static final int MAX_HISTORY_LIMIT = 20;
    private static final Pattern PLAIN_INITIAL_DIAGNOSIS = Pattern.compile("初步诊断\\s*[:：]\\s*([^；;\\n]+)");

    private static final FieldAliases CHIEF_COMPLAINT = new FieldAliases(
            List.of("chiefcomplaint", "chief_complaint", "主诉"));
    private static final FieldAliases PRESENT_ILLNESS = new FieldAliases(
            List.of("presentillness", "present_illness", "现病史"));
    private static final FieldAliases PHYSICAL_EXAM = new FieldAliases(
            List.of("physicalexam", "physical_exam", "体格检查", "查体"));
    private static final FieldAliases INITIAL_DIAGNOSIS = new FieldAliases(
            List.of("initialdiagnosis", "initial_diagnosis", "初步诊断", "诊断"));
    private static final FieldAliases MEDICATION = new FieldAliases(
            List.of("medicationsummary", "medication_summary", "medication", "medications",
                    "用药", "用药摘要", "处理计划", "treatmentplan", "treatment_plan"));

    private final ConsultationRecordMapper consultationMapper;
    private final EmrRecordMapper recordMapper;
    private final EmrRecordVersionMapper versionMapper;
    private final EmrArchiveMapper archiveMapper;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;

    public InternalEmrShareService(
            ConsultationRecordMapper consultationMapper,
            EmrRecordMapper recordMapper,
            EmrRecordVersionMapper versionMapper,
            EmrArchiveMapper archiveMapper,
            ObjectMapper objectMapper,
            SqlSession sqlSession
    ) {
        this.consultationMapper = consultationMapper;
        this.recordMapper = recordMapper;
        this.versionMapper = versionMapper;
        this.archiveMapper = archiveMapper;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
    }

    /** SH-EMR-02：门诊问诊 + 最新非 VOID 门诊病历合并后的脱敏摘要。 */
    public OutpatientEmrSummaryView outpatientSummary(String registrationId, String purpose) {
        authorizeInternal(purpose);
        long regId = parsePositiveId(registrationId, "挂号单编号");
        flush();
        ConsultationRecordEntity consultation = consultationMapper.selectOne(
                new LambdaQueryWrapper<ConsultationRecordEntity>()
                        .eq(ConsultationRecordEntity::getRegistrationId, regId)
                        .last("LIMIT 1"));
        EmrRecordEntity record = recordMapper.selectOne(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRegistrationId, regId)
                .eq(EmrRecordEntity::getEmrCategory, OUTPATIENT)
                .ne(EmrRecordEntity::getStatus, VOID)
                .orderByDesc(EmrRecordEntity::getUpdatedAt)
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT 1"));
        if (consultation == null && record == null) {
            throw new DomainExceptions.ResourceNotFoundException("挂号单不存在或没有可共享的问诊/门诊病历");
        }
        EmrRecordVersionEntity version = record == null ? null : currentVersion(record);
        String patientId = consultation != null && consultation.getPatientId() != null
                ? Long.toString(consultation.getPatientId())
                : record == null ? null : text(record.getPatientId());
        String doctorId = consultation != null && consultation.getDoctorId() != null
                ? Long.toString(consultation.getDoctorId())
                : record == null ? null : text(record.getAuthorDoctorId());
        String chiefComplaint = firstNonBlank(
                consultation == null ? null : normalizeText(consultation.getChiefComplaint()),
                sectionValue(version, CHIEF_COMPLAINT)
        );
        String presentIllness = firstNonBlank(
                consultation == null ? null : normalizeText(consultation.getPresentIllness()),
                sectionValue(version, PRESENT_ILLNESS)
        );
        String physicalExam = firstNonBlank(
                consultation == null ? null : normalizeText(consultation.getPhysicalExam()),
                sectionValue(version, PHYSICAL_EXAM)
        );
        String initialDiagnosis = firstNonBlank(
                consultation == null ? null : normalizeText(consultation.getInitialDiagnosis()),
                sectionValue(version, INITIAL_DIAGNOSIS)
        );
        String recordStatus = record != null ? record.getStatus() : consultation.getStatus();
        return new OutpatientEmrSummaryView(
                Long.toString(regId),
                patientId,
                doctorId,
                chiefComplaint,
                presentIllness,
                physicalExam,
                initialDiagnosis,
                recordStatus
        );
    }

    /** SH-EMR-03：患者已签名/已归档病历的脱敏历史摘要，严格按归档版本披露。 */
    public List<PatientEmrHistoryItem> patientHistory(
            String patientId,
            String purpose,
            String registrationId,
            String limit
    ) {
        authorizeInternal(purpose);
        long pid = parsePositiveId(patientId, "患者编号");
        parsePositiveId(registrationId, "挂号单编号");
        int safeLimit = parseLimit(limit);
        flush();
        List<EmrRecordEntity> records = recordMapper.selectList(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getPatientId, pid)
                .in(EmrRecordEntity::getStatus, List.of("SIGNED", "ARCHIVED"))
                .orderByDesc(EmrRecordEntity::getRecordDate)
                .orderByDesc(EmrRecordEntity::getCreatedAt)
                .orderByDesc(EmrRecordEntity::getId)
                .last("LIMIT " + safeLimit));
        if (records.isEmpty()) {
            return List.of();
        }
        List<Long> recordIds = records.stream().map(EmrRecordEntity::getId).toList();
        List<EmrArchiveEntity> allArchives = archiveMapper.selectList(new LambdaQueryWrapper<EmrArchiveEntity>()
                .in(EmrArchiveEntity::getRecordId, recordIds)
                .orderByDesc(EmrArchiveEntity::getArchivedAt)
                .orderByDesc(EmrArchiveEntity::getId));
        Map<Long, List<EmrArchiveEntity>> archivesByRecord = new LinkedHashMap<>();
        for (EmrArchiveEntity archive : allArchives) {
            archivesByRecord.computeIfAbsent(archive.getRecordId(), ignored -> new ArrayList<>()).add(archive);
        }

        List<ArchiveDisclosure> disclosures = new ArrayList<>();
        Set<Long> versionIds = new LinkedHashSet<>();
        for (EmrRecordEntity record : records) {
            ArchiveDisclosure disclosure = disclosureFor(record, archivesByRecord.getOrDefault(record.getId(), List.of()));
            disclosures.add(disclosure);
            if (disclosure.versionId() != null) {
                versionIds.add(disclosure.versionId());
            }
        }
        Map<Long, EmrRecordVersionEntity> versions = new HashMap<>();
        if (!versionIds.isEmpty()) {
            for (EmrRecordVersionEntity version : versionMapper.selectList(
                    new LambdaQueryWrapper<EmrRecordVersionEntity>().in(EmrRecordVersionEntity::getId, versionIds))) {
                versions.put(version.getId(), version);
            }
        }
        Map<Long, ConsultationRecordEntity> consultationCache = new HashMap<>();
        List<PatientEmrHistoryItem> result = new ArrayList<>();
        for (int i = 0; i < records.size(); i++) {
            EmrRecordEntity record = records.get(i);
            ArchiveDisclosure disclosure = disclosures.get(i);
            EmrRecordVersionEntity version = disclosure.versionId() == null ? null : versions.get(disclosure.versionId());
            if (version != null && version.getRecordId() != null && !version.getRecordId().equals(record.getId())) {
                version = null;
            }
            String initialDiagnosis = sectionValue(version, INITIAL_DIAGNOSIS);
            if (initialDiagnosis == null && version != null) {
                initialDiagnosis = extractDiagnosisFromPlainText(version.getPlainText());
            }
            if (initialDiagnosis == null && record.getRegistrationId() != null) {
                ConsultationRecordEntity consultation = consultationFor(record.getRegistrationId(), consultationCache);
                if (consultation != null) {
                    initialDiagnosis = normalizeText(consultation.getInitialDiagnosis());
                }
            }
            String summary = summaryText(version);
            // SH-EMR-03 别名字段：diagnosisSummary=initialDiagnosis；
            // medicationSummary 优先取用药/处理计划段，无该段时回退 summary（与既有字段同源脱敏）。
            String medicationSummary = firstNonBlank(sectionValue(version, MEDICATION), summary);
            result.add(new PatientEmrHistoryItem(
                    Long.toString(record.getId()),
                    record.getEmrCategory(),
                    record.getRecordType(),
                    record.getRecordDate(),
                    record.getTitle(),
                    initialDiagnosis,
                    summary,
                    initialDiagnosis,
                    medicationSummary,
                    record.getStatus(),
                    disclosure.qcRevisionNotice()
            ));
        }
        return List.copyOf(result);
    }

    private ArchiveDisclosure disclosureFor(EmrRecordEntity record, List<EmrArchiveEntity> archives) {
        if (archives.isEmpty()) {
            boolean notice = RETURNED_QC.equals(record.getReviewStage());
            return new ArchiveDisclosure(record.getCurrentVersionId(), notice);
        }
        EmrArchiveEntity latestActive = archives.stream()
                .filter(archive -> ACTIVE.equals(archive.getStatus()))
                .findFirst()
                .orElse(null);
        boolean hasQcFlag = archives.stream().anyMatch(archive -> Integer.valueOf(1).equals(archive.getQcRevisionNotice()));
        if (latestActive != null) {
            boolean notice = RETURNED_QC.equals(record.getReviewStage()) || hasQcFlag;
            return new ArchiveDisclosure(latestActive.getVersionId(), notice);
        }
        boolean hasSuperseded = archives.stream().anyMatch(archive -> SUPERSEDED.equals(archive.getStatus()));
        if (hasSuperseded) {
            // 无 ACTIVE 归档仅存在 SUPERSEDED：不泄露未复签修订草稿内容，仅透出 qcRevisionNotice=true。
            return new ArchiveDisclosure(null, true);
        }
        boolean notice = RETURNED_QC.equals(record.getReviewStage()) || hasQcFlag;
        return new ArchiveDisclosure(null, notice);
    }

    private void authorizeInternal(String purpose) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        if (!actor.hasScope(SCOPE_SHEN_EMR_READ) && !actor.hasScope(SCOPE_INPATIENT_EMR_READ)) {
            throw new DomainExceptions.AccessDeniedForResourceException("缺少内部服务 scope: " + SCOPE_SHEN_EMR_READ);
        }
        String purposeText = purpose == null || purpose.isBlank() ? null : purpose.trim();
        if (purposeText == null) {
            throw new DomainExceptions.ValidationException("purpose 不能为空");
        }
        if (!PURPOSES.contains(purposeText)) {
            throw new DomainExceptions.ValidationException("purpose 必须为 EXAM_DIAGNOSIS 或 PHARMACY_REVIEW");
        }
    }

    private EmrRecordVersionEntity currentVersion(EmrRecordEntity record) {
        if (record.getCurrentVersionId() != null) {
            EmrRecordVersionEntity version = versionMapper.selectById(record.getCurrentVersionId());
            if (version != null) {
                return version;
            }
        }
        return versionMapper.selectOne(new LambdaQueryWrapper<EmrRecordVersionEntity>()
                .eq(EmrRecordVersionEntity::getRecordId, record.getId())
                .orderByDesc(EmrRecordVersionEntity::getVersionNo)
                .orderByDesc(EmrRecordVersionEntity::getId)
                .last("LIMIT 1"));
    }

    private ConsultationRecordEntity consultationFor(Long registrationId, Map<Long, ConsultationRecordEntity> cache) {
        if (cache.containsKey(registrationId)) {
            return cache.get(registrationId);
        }
        ConsultationRecordEntity consultation = consultationMapper.selectOne(
                new LambdaQueryWrapper<ConsultationRecordEntity>()
                        .eq(ConsultationRecordEntity::getRegistrationId, registrationId)
                        .last("LIMIT 1"));
        cache.put(registrationId, consultation);
        return consultation;
    }

    private String sectionValue(EmrRecordVersionEntity version, FieldAliases aliases) {
        if (version == null) {
            return null;
        }
        List<Section> sections;
        try {
            sections = EmrDocuments.read(objectMapper, version.getContentJson());
        } catch (RuntimeException ex) {
            return null;
        }
        for (Section section : sections) {
            String fromFields = fieldValue(section.fields(), aliases);
            if (fromFields != null) {
                return fromFields;
            }
            if (aliases.matches(section.code()) || aliases.matches(section.title())) {
                String content = normalizeText(section.content());
                if (content != null) {
                    return content;
                }
            }
        }
        return null;
    }

    private String fieldValue(JsonNode fields, FieldAliases aliases) {
        if (fields == null || !fields.isObject()) {
            return null;
        }
        var names = fields.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!aliases.matches(name)) {
                continue;
            }
            JsonNode value = fields.get(name);
            if (value != null && value.isValueNode() && !value.isNull()) {
                String text = normalizeText(value.asText());
                if (text != null) {
                    return text;
                }
            }
        }
        return null;
    }

    private String extractDiagnosisFromPlainText(String plainText) {
        if (plainText == null || plainText.isBlank()) {
            return null;
        }
        Matcher matcher = PLAIN_INITIAL_DIAGNOSIS.matcher(plainText);
        if (matcher.find()) {
            return normalizeText(matcher.group(1));
        }
        return null;
    }

    private String summaryText(EmrRecordVersionEntity version) {
        if (version == null) {
            return null;
        }
        String plain = version.getPlainText();
        if (plain == null || plain.isBlank()) {
            try {
                StringBuilder builder = new StringBuilder();
                for (Section section : EmrDocuments.read(objectMapper, version.getContentJson())) {
                    if (section.content() != null && !section.content().isBlank()) {
                        if (!builder.isEmpty()) {
                            builder.append('\n');
                        }
                        builder.append(section.content());
                    }
                }
                plain = builder.toString();
            } catch (RuntimeException ex) {
                plain = "";
            }
        }
        if (plain == null) {
            return null;
        }
        String redacted = EmrRedactor.redact(plain, List.of());
        return EmrRules.clip(redacted, SUMMARY_MAX_LENGTH);
    }

    private static String normalizeText(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String redacted = EmrRedactor.redact(value.trim(), List.of());
        return redacted.isBlank() ? null : redacted;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private static long parsePositiveId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "必须为正整数");
        }
    }

    private static int parseLimit(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_HISTORY_LIMIT;
        }
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("limit 必须为 1～20 的整数");
        }
        if (value < 1 || value > MAX_HISTORY_LIMIT) {
            throw new DomainExceptions.ValidationException("limit 必须在 1～20 之间");
        }
        return value;
    }

    private void flush() {
        sqlSession.flushStatements();
        sqlSession.clearCache();
    }

    private record ArchiveDisclosure(Long versionId, boolean qcRevisionNotice) {
    }

    private record FieldAliases(List<String> aliases) {
        private boolean matches(String raw) {
            if (raw == null || raw.isBlank()) {
                return false;
            }
            String text = raw.trim().toLowerCase(Locale.ROOT)
                    .replace("_", "")
                    .replace("-", "")
                    .replace(" ", "");
            for (String alias : aliases) {
                String normalized = alias.toLowerCase(Locale.ROOT)
                        .replace("_", "")
                        .replace("-", "")
                        .replace(" ", "");
                if (!normalized.isEmpty() && text.contains(normalized)) {
                    return true;
                }
            }
            return false;
        }
    }
}
