package com.carelink.inpatient.infrastructure.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.carelink.inpatient.application.port.LiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubLiExamPort;
import com.carelink.inpatient.infrastructure.integration.stub.StubOutpatientPort;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyEventEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.AllergyProfileEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordVersionEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrSignatureEntity;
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
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrSignatureMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.EmrTemplateMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientApplicationMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.PatientAllergyMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.fasterxml.jackson.core.JsonProcessingException;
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
    private final EmrSignatureMapper emrSignatureMapper;
    private final EmrTemplateMapper emrTemplateMapper;
    private final ExecutionTaskMapper executionTaskMapper;
    private final DemoFullScenarioSeeder fullScenarioSeeder;
    private final ObjectMapper objectMapper;
    private final DemoMockEmrSeedHelper emrSeedHelper;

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
            EmrSignatureMapper emrSignatureMapper,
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
        this.emrSignatureMapper = emrSignatureMapper;
        this.emrTemplateMapper = emrTemplateMapper;
        this.executionTaskMapper = executionTaskMapper;
        this.fullScenarioSeeder = fullScenarioSeeder;
        this.objectMapper = objectMapper;
        this.emrSeedHelper = new DemoMockEmrSeedHelper(
                objectMapper, emrRecordMapper, emrRecordVersionMapper, emrSignatureMapper, emrTemplateMapper);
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
    public void seedDemoHistoricalEmrRecords() {
        emrSeedHelper.seedDemoHistoricalEmrRecords();
    }

    public void seedDemoInpatientEmrRecords() {
        InpatientEncounterEntity encounter = findSeedEncounter();
        if (encounter == null || encounter.getId() == null) {
            return;
        }
        emrSeedHelper.seedDemoInpatientEmrRecords(encounter, today());
    }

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

    /**
     * 在院患者（住院号序号 1）的住院电子病历：
     * 1 份已签名入院记录 + 2 份草稿病程记录（幂等，按 record_no 查重存在即跳过）。
     */


    /**
     * 已签名种子病历补 VALID 签名行（contentHash 与当前版本一致），
     * 否则归档确认会被「缺少与当前版本一致的有效签名」409 拒绝。幂等 upsert。
     */

    /**
     * 种子病历创建时间按临床顺序错开：病历日期当天按类型时点
     * （入院 09 时 → 首次 11 时 → 查房/日常 15 时 → 出院 16 时，上海时间转 UTC）；
     * 若时点晚于当前时刻（当天病历），按时点差回退分钟数封顶，保证同日顺序不乱。
     */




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
        event.setAction("SEED_INIT");
        event.setActorUserId(DEMO_ACTOR_ID);
        event.setReason("过敏档案初始化");
        event.setSnapshot(snapshot.toString());
        event.setCreatedAt(now);
        allergyEventMapper.insert(event);
    }

    /**
     * 护理任务（W01 / 住院号序号 1，今日 9 条固定 planId）：
     * 4011 白班 6 条（含已完成/执行中/高危已分派/宣教/雾化/跳过）、4012 小夜 2 条、待分派 1 条。
     * 启动与重置均按 plan_id 幂等 upsert，重置时覆盖恢复全部基线字段。
     */
    public void seedDemoNursing() {
        WardEntity ward = wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getWardCode, "W01")
                .last("LIMIT 1"));
        InpatientEncounterEntity encounter = findSeedEncounter();
        if (ward == null || ward.getId() == null || encounter == null || encounter.getId() == null) {
            return;
        }
        long wardId = ward.getId();
        long encounterId = encounter.getId();
        LocalDate day = today();
        // 相对 now 锚定（DemoSeedTimes）：已完成/跳过封顶不晚于 now 且仍在今日，
        // 执行中开始距 now 不足 2 小时，待执行顺延到 now 之后今日剩余时段，避免晚间逾期堆积/清晨未来已完成。
        LocalDateTime now = DemoSeedTimes.nowUtc();

        LocalDateTime vitalsPlanned = DemoSeedTimes.pastToday(shanghaiAt(day, 8, 30), now, 90, 5);
        upsertDemoNursingTask(
                9910001L, encounterId, wardId, "MONITORING", "生命体征监测", null,
                4011L, "DAY", vitalsPlanned, "COMPLETED",
                DemoSeedTimes.earlier(vitalsPlanned.plusMinutes(2), now),
                DemoSeedTimes.earlier(vitalsPlanned.plusMinutes(10), now),
                "体温 36.7℃，血压 126/78 mmHg，已记录", null, 0, new BigDecimal("1.00")
        );
        LocalDateTime infusionStarted = DemoSeedTimes.inProgressStartedAt(shanghaiAt(day, 9, 2), now);
        upsertDemoNursingTask(
                9910002L, encounterId, wardId, "MEDICATION", "0.9%氯化钠 250ml 静脉滴注", null,
                4011L, "DAY", infusionStarted.minusMinutes(2), "IN_PROGRESS",
                infusionStarted, null, null, null, 0, new BigDecimal("1.50")
        );
        upsertDemoNursingTask(
                9910003L, encounterId, wardId, "MEDICATION", "头孢曲松钠 2g 静脉滴注",
                "高危药品双人核对后执行",
                4011L, "DAY", DemoSeedTimes.futureToday(shanghaiAt(day, 10, 0), now, 45, 50), "ASSIGNED",
                null, null, null, null, 1, new BigDecimal("2.00")
        );
        upsertDemoNursingTask(
                9910004L, encounterId, wardId, "EDUCATION", "社区获得性肺炎健康宣教",
                "指导有效咳嗽与深呼吸训练",
                4011L, "DAY", DemoSeedTimes.futureToday(shanghaiAt(day, 14, 0), now, 105, 40), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("0.80")
        );
        upsertDemoNursingTask(
                9910005L, encounterId, wardId, "NURSING_CARE", "雾化吸入治疗",
                "雾化后协助拍背排痰",
                4011L, "DAY", DemoSeedTimes.futureToday(shanghaiAt(day, 16, 30), now, 165, 30), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.20")
        );
        upsertDemoNursingTask(
                9910006L, encounterId, wardId, "LAB_COLLECT", "餐前血糖采集", null,
                4011L, "DAY", DemoSeedTimes.pastToday(shanghaiAt(day, 12, 0), now, 60, 20), "SKIPPED",
                null, null, null, "患者外出检查未在床", 0, new BigDecimal("0.50")
        );
        upsertDemoNursingTask(
                9910007L, encounterId, wardId, "MONITORING", "晚间生命体征监测", null,
                4012L, "EVENING", DemoSeedTimes.futureToday(shanghaiAt(day, 17, 30), now, 225, 20), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("1.00")
        );
        upsertDemoNursingTask(
                9910008L, encounterId, wardId, "MEDICATION", "睡前口服药发放", null,
                4012L, "EVENING", DemoSeedTimes.futureToday(shanghaiAt(day, 18, 0), now, 285, 10), "ASSIGNED",
                null, null, null, null, 0, new BigDecimal("0.80")
        );
        upsertDemoNursingTask(
                9910009L, encounterId, wardId, "NURSING_CARE", "待分派：雾化吸入治疗",
                "待护士长派工",
                null, "DAY", DemoSeedTimes.futureToday(shanghaiAt(day, 15, 0), now, 75, 45), "PENDING",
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
            task.setCreatedAt(DemoSeedTimes.earlier(
                    plannedAt.minusHours(1), DemoSeedTimes.nowUtc().minusMinutes(5)));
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
                .set(ExecutionTaskEntity::getCreatedAt, DemoSeedTimes.earlier(
                        plannedAt.minusHours(1), now.minusMinutes(5)))
                .set(ExecutionTaskEntity::getUpdatedBy, DEMO_NURSE_ID)
                .set(ExecutionTaskEntity::getUpdatedAt, now)
                .set(ExecutionTaskEntity::getVersion, nextVersion));
    }

    /** 种子住院记录（序号 1）定位：固定流水尾号或旧 DEMO 编号，跨日重种不丢行。 */
    private InpatientEncounterEntity findSeedEncounter() {
        return encounterMapper.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .and(w -> w.apply("inpatient_no LIKE {0}",
                                DemoSeedNumbers.tailPattern("IP", DemoSeedNumbers.inpatientSequence(1)))
                        .or().eq(InpatientEncounterEntity::getInpatientNo, "IP-DEMO-001"))
                .last("LIMIT 1"));
    }

    /** 种子病历定位：固定流水尾号或旧 DEMO 编号。 */

    private void seedDemoInpatient() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        InpatientApplicationEntity application = applicationMapper.selectOne(
                new LambdaQueryWrapper<InpatientApplicationEntity>()
                        .and(w -> w.apply("apply_no LIKE {0}",
                                        DemoSeedNumbers.tailPattern("ZYSQ", 1001))
                                .or().eq(InpatientApplicationEntity::getApplyNo, "ZYSQ-DEMO-001"))
                        .last("LIMIT 1"));
        if (application == null) {
            application = new InpatientApplicationEntity();
            application.setVersion(0);
            application.setApplyNo(DemoSeedNumbers.applicationNo(1));
            application.setPatientId(10001L);
            application.setSourceType("INTERNAL");
            application.setApplicantDoctorId(DEMO_ACTOR_ID);
            application.setApplicantDepartmentId(1001L);
            application.setTargetDepartmentId(1001L);
            application.setPreliminaryDiagnosisCode("J18.9");
            application.setPreliminaryDiagnosisName("社区获得性肺炎");
            application.setAdmissionReason("社区获得性肺炎收住院治疗");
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

        InpatientEncounterEntity encounter = findSeedEncounter();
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
            encounter.setInpatientNo(DemoSeedNumbers.inpatientNo(1));
            encounter.setApplicationId(application.getId());
            encounter.setPatientId(10001L);
            encounter.setAdmittingDepartmentId(1001L);
            encounter.setWardId(ward.getId());
            encounter.setRoomId(room.getId());
            encounter.setBedId(bed.getId());
            encounter.setAttendingDoctorId(DEMO_ACTOR_ID);
            encounter.setPrimaryNurseId(DEMO_NURSE_ID);
            encounter.setCareLevelId(careLevel == null ? null : careLevel.getId());
            encounter.setAdmissionType("TRANSFER");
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

        // 旧编号行迁移：申请号/住院号改为真实格式（FullSeeder 随后按尾号命中同一行）
        application.setApplyNo(DemoSeedNumbers.applicationNo(1));
        if (!DemoSeedNumbers.inpatientNo(1).equals(encounter.getInpatientNo())) {
            encounterMapper.update(null, new LambdaUpdateWrapper<InpatientEncounterEntity>()
                    .eq(InpatientEncounterEntity::getId, encounter.getId())
                    .set(InpatientEncounterEntity::getInpatientNo, DemoSeedNumbers.inpatientNo(1)));
            encounter.setInpatientNo(DemoSeedNumbers.inpatientNo(1));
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
            assignment.setReason("收住院治疗");
            assignment.setAssignedBy(DEMO_NURSE_ID);
            LocalDateTime assignmentStartedAt =
                    encounter.getAdmissionTime() == null ? now : encounter.getAdmissionTime();
            // 预留必须早于启用，避免 reserved 晚于 started 的倒挂
            assignment.setReservedAt(assignmentStartedAt.minusMinutes(30));
            assignment.setStartedAt(assignmentStartedAt);
            assignment.setApprovalLevel("HEAD_NURSE");
            assignment.setCreatedBy(DEMO_NURSE_ID);
            assignment.setUpdatedBy(DEMO_NURSE_ID);
            bedAssignmentMapper.insert(assignment);
        } else if (existingAssignment.getStartedAt() != null
                && (existingAssignment.getReservedAt() == null
                || existingAssignment.getReservedAt().isAfter(existingAssignment.getStartedAt()))) {
            // 旧种子 reserved=now 晚于 started 的倒挂行，重种时自愈
            bedAssignmentMapper.update(null, new LambdaUpdateWrapper<BedAssignmentEntity>()
                    .eq(BedAssignmentEntity::getId, existingAssignment.getId())
                    .set(BedAssignmentEntity::getReservedAt,
                            existingAssignment.getStartedAt().minusMinutes(30))
                    .set(BedAssignmentEntity::getUpdatedAt, now));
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

}
