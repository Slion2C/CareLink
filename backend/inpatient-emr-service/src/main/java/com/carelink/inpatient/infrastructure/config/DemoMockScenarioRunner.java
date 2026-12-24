package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.infrastructure.integration.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyEventEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyProfileEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrTemplateEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.PatientAllergyEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyEventMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.AllergyProfileMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrRecordVersionMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientAllergyMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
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
 * 仅本地演示（seed.enabled + demo-auth-enabled + local-stub）装配的场景数据初始化器。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnProperty(name = "carelink.security.demo-auth-enabled", havingValue = "true")
@ConditionalOnExpression("'${carelink.seed.enabled:false}' == 'true' and '${carelink.integration.mode:local-stub}' == 'local-stub'")
public class DemoMockScenarioRunner implements ApplicationRunner {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long DEMO_ACTOR_ID = 3001L;
    private static final long DEMO_NURSE_ID = 4010L;

    private final ObjectProvider<DemoMockScenarioRunner> self;
    private final DemoSeedRunner demoSeedRunner;
    private final StubOutpatientPort stubOutpatientPort;
    private final StubLiExamPort stubLiExamPort;
    private final AllergyProfileMapper allergyProfileMapper;
    private final PatientAllergyMapper patientAllergyMapper;
    private final AllergyEventMapper allergyEventMapper;
    private final InpatientEncounterMapper encounterMapper;
    private final InpatientApplicationMapper applicationMapper;
    private final BedMapper bedMapper;
    private final WardMapper wardMapper;
    private final RoomMapper roomMapper;
    private final CareLevelMapper careLevelMapper;
    private final BedAssignmentMapper bedAssignmentMapper;
    private final EmrRecordMapper emrRecordMapper;
    private final EmrRecordVersionMapper emrRecordVersionMapper;
    private final EmrTemplateMapper emrTemplateMapper;
    private final ExecutionTaskMapper executionTaskMapper;
    private final DemoFullScenarioSeeder fullScenarioSeeder;
    private final ObjectMapper objectMapper;

    public DemoMockScenarioRunner(
            ObjectProvider<DemoMockScenarioRunner> self,
            DemoSeedRunner demoSeedRunner,
            StubOutpatientPort stubOutpatientPort,
            StubLiExamPort stubLiExamPort,
            AllergyProfileMapper allergyProfileMapper,
            PatientAllergyMapper patientAllergyMapper,
            AllergyEventMapper allergyEventMapper,
            InpatientEncounterMapper encounterMapper,
            InpatientApplicationMapper applicationMapper,
            BedMapper bedMapper,
            WardMapper wardMapper,
            RoomMapper roomMapper,
            CareLevelMapper careLevelMapper,
            BedAssignmentMapper bedAssignmentMapper,
            EmrRecordMapper emrRecordMapper,
            EmrRecordVersionMapper emrRecordVersionMapper,
            EmrTemplateMapper emrTemplateMapper,
            ExecutionTaskMapper executionTaskMapper,
            DemoFullScenarioSeeder fullScenarioSeeder,
            ObjectMapper objectMapper
    ) {
        this.self = self;
        this.demoSeedRunner = demoSeedRunner;
        this.stubOutpatientPort = stubOutpatientPort;
        this.stubLiExamPort = stubLiExamPort;
        this.allergyProfileMapper = allergyProfileMapper;
        this.patientAllergyMapper = patientAllergyMapper;
        this.allergyEventMapper = allergyEventMapper;
        this.encounterMapper = encounterMapper;
        this.applicationMapper = applicationMapper;
        this.bedMapper = bedMapper;
        this.wardMapper = wardMapper;
        this.roomMapper = roomMapper;
        this.careLevelMapper = careLevelMapper;
        this.bedAssignmentMapper = bedAssignmentMapper;
        this.emrRecordMapper = emrRecordMapper;
        this.emrRecordVersionMapper = emrRecordVersionMapper;
        this.emrTemplateMapper = emrTemplateMapper;
        this.executionTaskMapper = executionTaskMapper;
        this.fullScenarioSeeder = fullScenarioSeeder;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        self.getObject().seedDemoScenarios();
    }

    public LocalDate today() {
        return LocalDate.now(SHANGHAI);
    }

    @Transactional
    public void seedDemoScenarios() {
        demoSeedRunner.seed();
        seedDemoScenarioBaseline();
    }

    @Transactional
    public void resetDemoQueue() {
        resetDemoScenarios();
    }

    @Transactional
    public void resetDemoScenarios() {
        seedDemoScenarioBaseline();
    }

    private void seedDemoScenarioBaseline() {
        stubOutpatientPort.seedLocalDemoQueue(today());
        seedDemoExamCatalog();
        seedAllergyProfiles();
        seedDemoInpatient();
        seedDemoNursing();
        seedDemoInpatientEmrRecords();
        seedDemoHistoricalEmrRecords();
        fullScenarioSeeder.seedAll();
    }

    /**
     * 本地演示专用检查项目：核磁共振（仪器全部维修）与骨密度测定（无可用仪器）。
     * 通过 registerDemoTechnology 按 ID 幂等覆盖，不影响 test profile 的基线 4 项目录。
     */
    private void seedDemoExamCatalog() {
        stubLiExamPort.registerDemoTechnology(new LiExamPort.MedicalTechItem(
                "37",
                "核磁共振",
                "CHECK",
                new BigDecimal("580.00"),
                "MRI",
                "1001",
                true,
                false,
                "ALL_EQUIPMENT_MAINTENANCE"
        ));
        stubLiExamPort.registerDemoTechnology(new LiExamPort.MedicalTechItem(
                "38",
                "骨密度测定",
                "CHECK",
                new BigDecimal("120.00"),
                "BMD",
                "1001",
                true,
                false,
                "NO_EQUIPMENT"
        ));
    }

    /**
     * 本地演示历史已签名门诊病历（幂等，按 record_no 查重存在即跳过）。
     * 患者 10002 不预置任何病历，保留零病历 + UNKNOWN 过敏对照样本。
     */
    public void seedDemoHistoricalEmrRecords() {
        seedHistoricalRecord(
                "EMR-DEMO-HIST-10001-0",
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
                "EMR-DEMO-HIST-10001-1",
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
                "EMR-DEMO-HIST-10001-2",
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
                "EMR-DEMO-HIST-10001-3",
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
                "EMR-DEMO-HIST-10005-1",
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

    /**
     * 本地演示在院患者 IP-DEMO-001 的 mock 住院电子病历：
     * 1 份已签名入院记录 + 2 份草稿病程记录（幂等，按 record_no 查重存在即跳过）。
     */
    public void seedDemoInpatientEmrRecords() {
        InpatientEncounterEntity encounter = encounterMapper.selectOne(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getInpatientNo, "IP-DEMO-001")
                        .last("LIMIT 1"));
        if (encounter == null || encounter.getId() == null) {
            return;
        }
        LocalDate today = today();
        seedInpatientRecord(
                encounter.getId(),
                "EMR-DEMO-INP-10001-ADM",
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
                "EMR-DEMO-INP-10001-FIRST",
                "FIRST_COURSE",
                "TPL_FIRST_COURSE",
                "首次病程记录",
                today.minusDays(1),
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
                "EMR-DEMO-INP-10001-ROUND",
                "DAILY_COURSE",
                "TPL_FIRST_COURSE",
                "日常病程记录（入院第2天）",
                today,
                2,
                "DRAFT",
                "RESIDENT_DRAFT",
                null,
                false,
                List.of(
                        new DemoSection("chiefComplaint", "病情变化",
                                "入院第 2 天，患者咳嗽较前减轻，体温降至 37.4℃，精神食欲改善。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 37.4℃，脉搏 84 次/分，血压 122/76 mmHg，右下肺湿啰音较前减少。"),
                        new DemoSection("diagnosis", "目前诊断", "社区获得性肺炎（右下肺）"),
                        new DemoSection("treatmentPlan", "处理计划",
                                "继续当前抗感染方案，明日复查血常规及 CRP。")
                )
        );
    }

    private void seedInpatientRecord(
            long encounterId,
            String recordNo,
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
        Long existing = emrRecordMapper.selectCount(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRecordNo, recordNo));
        if (existing != null && existing > 0) {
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
        String contentJson = ConfigJson.write(objectMapper, content);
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
        record.setSignedAt(signed ? now : null);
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
        emrRecordVersionMapper.insert(version);

        emrRecordMapper.update(null, new LambdaUpdateWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, record.getId())
                .set(EmrRecordEntity::getCurrentVersionId, version.getId())
                .set(EmrRecordEntity::getUpdatedAt, now));
    }

    private void seedHistoricalRecord(
            String recordNo,
            long patientId,
            long registrationId,
            String recordType,
            String templateCode,
            String title,
            LocalDate recordDate,
            List<DemoSection> contentSections
    ) {
        Long existing = emrRecordMapper.selectCount(new LambdaQueryWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getRecordNo, recordNo));
        if (existing != null && existing > 0) {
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
        String contentJson = ConfigJson.write(objectMapper, content);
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
        record.setSignedAt(now);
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
        emrRecordVersionMapper.insert(version);

        emrRecordMapper.update(null, new LambdaUpdateWrapper<EmrRecordEntity>()
                .eq(EmrRecordEntity::getId, record.getId())
                .set(EmrRecordEntity::getCurrentVersionId, version.getId())
                .set(EmrRecordEntity::getUpdatedAt, now));
    }

    private static String sha256Hex(String text) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private void seedAllergyProfiles() {
        seedAllergyProfile(10001L, "NONE_KNOWN", List.of());
        seedAllergyProfile(10002L, "UNKNOWN", List.of());
        seedAllergyProfile(10005L, "HAS_ALLERGY", List.of(
                new DemoAllergy("DRUG", "青霉素", "重度皮疹", "SEVERE", "CONFIRMED"),
                new DemoAllergy("DRUG", "头孢克洛", "待核实药物过敏史", "MODERATE", "PENDING")
        ));
    }

    private void seedAllergyProfile(long patientId, String status, List<DemoAllergy> items) {
        if (allergyProfileMapper.selectById(patientId) != null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        AllergyProfileEntity profile = new AllergyProfileEntity();
        profile.setPatientId(patientId);
        profile.setAllergyStatus(status);
        profile.setVersion(1);
        if (!"UNKNOWN".equals(status)) {
            profile.setReviewedBy(DEMO_ACTOR_ID);
            profile.setReviewedAt(now);
        }
        profile.setUpdatedAt(now);
        allergyProfileMapper.insert(profile);

        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("patientId", Long.toString(patientId));
        snapshot.put("allergyStatus", status);
        snapshot.put("version", 1);
        ArrayNode itemNodes = snapshot.putArray("items");
        for (DemoAllergy item : items) {
            PatientAllergyEntity row = new PatientAllergyEntity();
            row.setPatientId(patientId);
            row.setAllergyType(item.allergyType());
            row.setAllergenName(item.allergenName());
            row.setReaction(item.reaction());
            row.setSeverity(item.severity());
            row.setSourceType("STAFF_RECORDED");
            row.setStatus(item.status());
            row.setRecordedBy(DEMO_ACTOR_ID);
            if (!"PENDING".equals(item.status())) {
                row.setReviewedBy(DEMO_ACTOR_ID);
                row.setReviewedAt(now);
            }
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            patientAllergyMapper.insert(row);
            ObjectNode node = itemNodes.addObject();
            node.put("allergyId", Long.toString(row.getId()));
            node.put("allergyType", item.allergyType());
            node.put("allergenName", item.allergenName());
            node.put("reaction", item.reaction());
            node.put("severity", item.severity());
            node.put("sourceType", "STAFF_RECORDED");
            node.put("status", item.status());
        }

        AllergyEventEntity event = new AllergyEventEntity();
        event.setPatientId(patientId);
        event.setAllergyId(null);
        event.setProfileVersion(1);
        event.setAction("DEMO_SEED");
        event.setActorUserId(DEMO_ACTOR_ID);
        event.setReason("本地演示初始化过敏档案");
        event.setSnapshot(snapshot.toString());
        event.setCreatedAt(now);
        allergyEventMapper.insert(event);
    }

    /**
     * 本地演示护理任务（W01 / IP-DEMO-001 今日 9 条固定 planId）：
     * 4011 白班 6 条（含已完成/执行中/高危已分派/宣教/雾化/跳过）、4012 小夜 2 条、待分派 1 条。
     * 启动与重置均按 plan_id 幂等 upsert，重置时覆盖恢复全部基线字段。
     */
    public void seedDemoNursing() {
        WardEntity ward = wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getWardCode, "W01")
                .last("LIMIT 1"));
        InpatientEncounterEntity encounter = encounterMapper.selectOne(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getInpatientNo, "IP-DEMO-001")
                        .last("LIMIT 1"));
        if (ward == null || ward.getId() == null || encounter == null || encounter.getId() == null) {
            return;
        }
        long wardId = ward.getId();
        long encounterId = encounter.getId();
        LocalDate day = today();

        upsertDemoNursingTask(
                9910001L, encounterId, wardId, "MONITORING", "生命体征监测", null,
                4011L, "DAY", shanghaiAt(day, 8, 30), "COMPLETED",
                shanghaiAt(day, 8, 32), shanghaiAt(day, 8, 40),
                "体温 36.7℃，血压 126/78 mmHg，已记录", null, 0, new BigDecimal("1.00")
        );
        upsertDemoNursingTask(
                9910002L, encounterId, wardId, "MEDICATION", "0.9%氯化钠 250ml 静脉滴注", null,
                4011L, "DAY", shanghaiAt(day, 9, 0), "IN_PROGRESS",
                shanghaiAt(day, 9, 2), null, null, null, 0, new BigDecimal("1.50")
        );
        upsertDemoNursingTask(
                9910003L, encounterId, wardId, "MEDICATION", "头孢曲松钠 2g 静脉滴注",
                "高危药品双人核对后执行",
                4011L, "DAY", shanghaiAt(day, 10, 0), "ASSIGNED",
                null, null, null, null, 1, new BigDecimal("2.00")
        );
        upsertDemoNursingTask(
                9910004L, encounterId, wardId, "EDUCATION", "社区获得性肺炎健康宣教",
                "指导有效咳嗽与深呼吸训练",
                4011L, "DAY", shanghaiAt(day, 14, 0), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("0.80")
        );
        upsertDemoNursingTask(
                9910005L, encounterId, wardId, "NURSING_CARE", "雾化吸入治疗",
                "雾化后协助拍背排痰",
                4011L, "DAY", shanghaiAt(day, 16, 30), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.20")
        );
        upsertDemoNursingTask(
                9910006L, encounterId, wardId, "LAB_COLLECT", "餐前血糖采集", null,
                4011L, "DAY", shanghaiAt(day, 12, 0), "SKIPPED",
                null, null, null, "患者外出检查未在床", 0, new BigDecimal("0.50")
        );
        upsertDemoNursingTask(
                9910007L, encounterId, wardId, "MONITORING", "晚间生命体征监测", null,
                4012L, "EVENING", shanghaiAt(day, 17, 30), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.00")
        );
        upsertDemoNursingTask(
                9910008L, encounterId, wardId, "MEDICATION", "睡前口服药发放", null,
                4012L, "EVENING", shanghaiAt(day, 18, 0), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("0.80")
        );
        upsertDemoNursingTask(
                9910009L, encounterId, wardId, "NURSING_CARE", "待分派：雾化吸入治疗",
                "待护士长派工示范",
                null, "DAY", shanghaiAt(day, 15, 0), "PENDING",
                null, null, null, null, 0, new BigDecimal("1.20")
        );
    }

    private static LocalDateTime shanghaiAt(LocalDate day, int hour, int minute) {
        return day.atTime(hour, minute)
                .atZone(SHANGHAI)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    private void upsertDemoNursingTask(
            long planId,
            long encounterId,
            long wardId,
            String taskType,
            String title,
            String description,
            Long assignedNurseId,
            String shiftCode,
            LocalDateTime plannedAt,
            String status,
            LocalDateTime startedAt,
            LocalDateTime executedAt,
            String executionNote,
            String skipReason,
            int highRisk,
            BigDecimal points
    ) {
        ExecutionTaskEntity existing = executionTaskMapper.selectOne(
                new LambdaQueryWrapper<ExecutionTaskEntity>()
                        .eq(ExecutionTaskEntity::getPlanId, planId)
                        .last("LIMIT 1"));
        if (existing == null) {
            ExecutionTaskEntity task = new ExecutionTaskEntity();
            task.setVersion(0);
            task.setPlanId(planId);
            task.setEncounterId(encounterId);
            task.setWardId(wardId);
            task.setTaskType(taskType);
            task.setTitle(title);
            task.setDescription(description);
            task.setAssignedNurseId(assignedNurseId);
            task.setShiftCode(shiftCode);
            task.setPlannedAt(plannedAt);
            task.setStatus(status);
            task.setStartedAt(startedAt);
            task.setExecutedAt(executedAt);
            task.setExecutionNote(executionNote);
            task.setResultJson(null);
            task.setSkipReason(skipReason);
            task.setHighRisk(highRisk);
            task.setDoubleCheckBy(null);
            task.setDoubleCheckAt(null);
            task.setPoints(points);
            task.setCreatedBy(DEMO_NURSE_ID);
            task.setUpdatedBy(DEMO_NURSE_ID);
            executionTaskMapper.insert(task);
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        int nextVersion = (existing.getVersion() == null ? 0 : existing.getVersion()) + 1;
        executionTaskMapper.update(null, new LambdaUpdateWrapper<ExecutionTaskEntity>()
                .eq(ExecutionTaskEntity::getId, existing.getId())
                .set(ExecutionTaskEntity::getEncounterId, encounterId)
                .set(ExecutionTaskEntity::getWardId, wardId)
                .set(ExecutionTaskEntity::getTaskType, taskType)
                .set(ExecutionTaskEntity::getTitle, title)
                .set(ExecutionTaskEntity::getDescription, description)
                .set(ExecutionTaskEntity::getAssignedNurseId, assignedNurseId)
                .set(ExecutionTaskEntity::getShiftCode, shiftCode)
                .set(ExecutionTaskEntity::getPlannedAt, plannedAt)
                .set(ExecutionTaskEntity::getStatus, status)
                .set(ExecutionTaskEntity::getStartedAt, startedAt)
                .set(ExecutionTaskEntity::getExecutedAt, executedAt)
                .set(ExecutionTaskEntity::getExecutionNote, executionNote)
                .set(ExecutionTaskEntity::getResultJson, null)
                .set(ExecutionTaskEntity::getSkipReason, skipReason)
                .set(ExecutionTaskEntity::getHighRisk, highRisk)
                .set(ExecutionTaskEntity::getDoubleCheckBy, null)
                .set(ExecutionTaskEntity::getDoubleCheckAt, null)
                .set(ExecutionTaskEntity::getPoints, points)
                .set(ExecutionTaskEntity::getUpdatedBy, DEMO_NURSE_ID)
                .set(ExecutionTaskEntity::getUpdatedAt, now)
                .set(ExecutionTaskEntity::getVersion, nextVersion));
    }

    private void seedDemoInpatient() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        InpatientApplicationEntity application = applicationMapper.selectOne(
                new LambdaQueryWrapper<InpatientApplicationEntity>()
                        .eq(InpatientApplicationEntity::getApplyNo, "ZYSQ-DEMO-001")
                        .last("LIMIT 1"));
        if (application == null) {
            application = new InpatientApplicationEntity();
            application.setVersion(0);
            application.setApplyNo("ZYSQ-DEMO-001");
            application.setPatientId(10001L);
            application.setSourceType("INTERNAL");
            application.setApplicantDoctorId(DEMO_ACTOR_ID);
            application.setApplicantDepartmentId(1001L);
            application.setTargetDepartmentId(1001L);
            application.setPreliminaryDiagnosisCode("J18.9");
            application.setPreliminaryDiagnosisName("社区获得性肺炎");
            application.setAdmissionReason("本地演示预置在院患者");
            application.setPriority("NORMAL");
            application.setIsolationRequired(0);
            application.setStatus("ADMITTED");
            application.setAcceptedAt(now);
            application.setAcceptedBy(DEMO_NURSE_ID);
            application.setGreenChannel(0);
            application.setMissingInfoFlag(0);
            application.setSeverity("STABLE");
            application.setInsuranceType("EMPLOYEE_MI");
            application.setInsuranceOverridden(0);
            application.setCreatedBy(DEMO_ACTOR_ID);
            application.setUpdatedBy(DEMO_ACTOR_ID);
            applicationMapper.insert(application);
        }

        InpatientEncounterEntity encounter = encounterMapper.selectOne(
                new LambdaQueryWrapper<InpatientEncounterEntity>()
                        .eq(InpatientEncounterEntity::getInpatientNo, "IP-DEMO-001")
                        .last("LIMIT 1"));
        WardEntity ward = wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getWardCode, "W01")
                .last("LIMIT 1"));
        if (ward == null) {
            return;
        }
        RoomEntity room = roomMapper.selectOne(new LambdaQueryWrapper<RoomEntity>()
                .eq(RoomEntity::getWardId, ward.getId())
                .eq(RoomEntity::getRoomNo, "501")
                .last("LIMIT 1"));
        if (room == null) {
            return;
        }
        BedEntity bed = bedMapper.selectOne(new LambdaQueryWrapper<BedEntity>()
                .eq(BedEntity::getRoomId, room.getId())
                .eq(BedEntity::getBedNo, "501-01")
                .last("LIMIT 1"));
        if (bed == null) {
            return;
        }
        CareLevelEntity careLevel = careLevelMapper.selectOne(new LambdaQueryWrapper<CareLevelEntity>()
                .eq(CareLevelEntity::getLevelCode, "LEVEL_1")
                .last("LIMIT 1"));

        if (encounter == null) {
            encounter = new InpatientEncounterEntity();
            encounter.setVersion(0);
            encounter.setInpatientNo("IP-DEMO-001");
            encounter.setApplicationId(application.getId());
            encounter.setPatientId(10001L);
            encounter.setAdmittingDepartmentId(1001L);
            encounter.setWardId(ward.getId());
            encounter.setRoomId(room.getId());
            encounter.setBedId(bed.getId());
            encounter.setAttendingDoctorId(DEMO_ACTOR_ID);
            encounter.setPrimaryNurseId(DEMO_NURSE_ID);
            encounter.setCareLevelId(careLevel == null ? null : careLevel.getId());
            encounter.setAdmissionType("ELECTIVE");
            encounter.setAdmissionDiagnosisCode("J18.9");
            encounter.setAdmissionDiagnosisName("社区获得性肺炎");
            encounter.setStatus("IN_HOSPITAL");
            encounter.setAdmissionTime(now);
            encounter.setExpectedDischargeDate(today().plusDays(3));
            encounter.setInsuranceType("EMPLOYEE_MI");
            encounter.setSeverity("STABLE");
            encounter.setCreatedBy(DEMO_ACTOR_ID);
            encounter.setUpdatedBy(DEMO_ACTOR_ID);
            encounterMapper.insert(encounter);
        }

        application.setCurrentEncounterId(encounter.getId());
        application.setStatus("ADMITTED");
        application.setUpdatedBy(DEMO_ACTOR_ID);
        applicationMapper.updateById(application);

        bedMapper.update(null, new LambdaUpdateWrapper<BedEntity>()
                .eq(BedEntity::getId, bed.getId())
                .set(BedEntity::getStatus, "OCCUPIED")
                .set(BedEntity::getCurrentEncounterId, encounter.getId())
                .set(BedEntity::getUpdatedBy, DEMO_ACTOR_ID)
                .set(BedEntity::getUpdatedAt, now));

        // 按业务自然键（住院记录 + 床位 + ADMISSION）查重，禁止按 ACTIVE 状态计数导致释放后重置重复插入
        BedAssignmentEntity existingAssignment = bedAssignmentMapper.selectOne(
                new LambdaQueryWrapper<BedAssignmentEntity>()
                        .eq(BedAssignmentEntity::getEncounterId, encounter.getId())
                        .eq(BedAssignmentEntity::getBedId, bed.getId())
                        .eq(BedAssignmentEntity::getAssignmentType, "ADMISSION")
                        .orderByAsc(BedAssignmentEntity::getId)
                        .last("LIMIT 1"));
        if (existingAssignment == null) {
            BedAssignmentEntity assignment = new BedAssignmentEntity();
            assignment.setVersion(0);
            assignment.setEncounterId(encounter.getId());
            assignment.setBedId(bed.getId());
            assignment.setWardId(ward.getId());
            assignment.setRoomId(room.getId());
            assignment.setAssignmentType("ADMISSION");
            assignment.setStatus("ACTIVE");
            assignment.setReason("本地演示预置在院患者");
            assignment.setAssignedBy(DEMO_NURSE_ID);
            assignment.setReservedAt(now);
            assignment.setStartedAt(encounter.getAdmissionTime() == null ? now : encounter.getAdmissionTime());
            assignment.setApprovalLevel("HEAD_NURSE");
            assignment.setCreatedBy(DEMO_NURSE_ID);
            assignment.setUpdatedBy(DEMO_NURSE_ID);
            bedAssignmentMapper.insert(assignment);
        }
    }

    private record DemoAllergy(
            String allergyType,
            String allergenName,
            String reaction,
            String severity,
            String status
    ) {
    }

    private record DemoSection(String code, String title, String content) {
    }
}
