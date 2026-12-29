package com.carelink.inpatient.application.nursing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.nursing.CareLevelModels.CareLevelAssessmentRequest;
import com.carelink.inpatient.application.nursing.CareLevelModels.CareLevelAssessmentSummary;
import com.carelink.inpatient.application.nursing.CareLevelModels.CareLevelAssessmentView;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelAssessmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelAssessmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Phase 4（issue #23）护理级别分期评估：护士/护士长按病情分期（EARLY/PROGRESSIVE/LATE）
 * 评估护理级别并落 care_level_assessment 历史，已生效的最新评估同步 encounter.careLevelId；
 * effectiveDate 在未来的评估只标注待生效（pendingEffective），不提前变更当前级别，
 * 到期后在评估查询/计费时才同步生效。护理费按日分段由 ChargeService 读本表当日生效评估。
 * 病区范围校验与 Nursing/Charge 一致（wardId 或 wardCode 命中 actor.wardIds）。
 */
@Service
public class CareLevelAssessmentService {

    static final String STAGE_EARLY = "EARLY";
    static final String STAGE_PROGRESSIVE = "PROGRESSIVE";
    static final String STAGE_LATE = "LATE";
    static final Set<String> STAGES = Set.of(STAGE_EARLY, STAGE_PROGRESSIVE, STAGE_LATE);
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> ASSESSABLE_STATUSES = Set.of("IN_HOSPITAL", "PENDING_DISCHARGE");

    private final InpatientEncounterRepository encounterRepository;
    private final CareLevelMapper careLevelMapper;
    private final CareLevelAssessmentMapper assessmentMapper;
    private final WardRepository wardRepository;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public CareLevelAssessmentService(
            InpatientEncounterRepository encounterRepository,
            CareLevelMapper careLevelMapper,
            CareLevelAssessmentMapper assessmentMapper,
            WardRepository wardRepository,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.encounterRepository = encounterRepository;
        this.careLevelMapper = careLevelMapper;
        this.assessmentMapper = assessmentMapper;
        this.wardRepository = wardRepository;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public CareLevelAssessmentView create(
            String encounterId,
            String idempotencyKey,
            CareLevelAssessmentRequest command
    ) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.NURSE, RoleCode.HEAD_NURSE);
        long id = requiredId(encounterId, "住院记录编号");
        if (command == null) {
            throw new DomainExceptions.ValidationException("请求体不能为空");
        }
        long careLevelId = requiredId(command.careLevelId(), "护理级别编号");
        String stage = requireStage(command.stage());
        String basis = requireBasis(command.basis());
        if (command.effectiveDate() == null) {
            throw new DomainExceptions.ValidationException("生效日期不能为空");
        }
        return idempotencyGuard.execute(actor.userId(), "CARE-LEVEL-ASSESS:" + id, idempotencyKey,
                canonical(command), () -> {
                    // 评估人姓名远程解析在事务外，事务只落库返回行（事务内 Feign 清零）。
                    CareLevelAssessmentEntity row = write(() -> createLocked(
                            actor, id, careLevelId, stage, basis, command.effectiveDate()));
                    return toView(row, new HashMap<>(), new HashMap<>());
                });
    }

    public CareLevelAssessmentSummary summary(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireRole(
                RoleCode.NURSE, RoleCode.HEAD_NURSE,
                RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
        long id = requiredId(encounterId, "住院记录编号");
        // 查询即到期生效点：待生效评估到期后在此把 encounter 级别同步到已生效最新评估，
        // 未来评估仍只标注待生效。同步写在短事务内，评估人姓名远程解析移到事务外组装。
        SummaryData data = transactionTemplate.execute(status -> summaryLocked(actor, id));
        Map<Long, String> levelNames = new HashMap<>();
        Map<Long, String> assessorNames = new HashMap<>();
        List<CareLevelAssessmentView> views = data.history().stream()
                .map(row -> toView(row, levelNames, assessorNames))
                .toList();
        return new CareLevelAssessmentSummary(
                data.current() == null ? null : toView(data.current(), levelNames, assessorNames),
                data.suggestedStage(),
                data.suggestedCareLevelId(),
                views,
                data.pending() == null ? null : toView(data.pending(), levelNames, assessorNames)
        );
    }

    private record SummaryData(
            List<CareLevelAssessmentEntity> history,
            CareLevelAssessmentEntity current,
            CareLevelAssessmentEntity pending,
            String suggestedStage,
            String suggestedCareLevelId
    ) {
    }

    private SummaryData summaryLocked(AuthenticatedActor actor, long id) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = requireEncounter(id);
        assertWardReadScope(actor, encounter);
        List<CareLevelAssessmentEntity> history = historyOf(id);
        LocalDate today = businessToday();
        syncEncounterCareLevel(encounter, history, today, actorIdOrNull(actor));
        String suggestedStage = suggestedStage(encounter, clock);
        return new SummaryData(
                history,
                latestEffectiveOnOrBefore(history, today),
                nextPending(history, today),
                suggestedStage,
                suggestedCareLevelId(encounter, suggestedStage)
        );
    }

    private CareLevelAssessmentEntity createLocked(
            AuthenticatedActor actor,
            long encounterId,
            long careLevelId,
            String stage,
            String basis,
            LocalDate effectiveDate
    ) {
        sqlSession.clearCache();
        InpatientEncounterEntity encounter = lockEncounter(encounterId);
        assertWardScope(actor, encounter);
        if (!ASSESSABLE_STATUSES.contains(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院或待出院记录可以评估护理级别");
        }
        CareLevelEntity level = careLevelMapper.selectById(careLevelId);
        if (level == null || !"ACTIVE".equals(level.getStatus())) {
            throw new DomainExceptions.ValidationException("护理级别不存在或已停用");
        }
        LocalDateTime now = utcNow();
        Long actorId = actorId(actor);
        CareLevelAssessmentEntity row = new CareLevelAssessmentEntity();
        row.setVersion(0);
        row.setEncounterId(encounterId);
        row.setCareLevelId(careLevelId);
        row.setStage(stage);
        row.setBasis(basis);
        row.setEffectiveDate(effectiveDate);
        row.setAssessorId(actorId);
        row.setAssessedAt(now);
        row.setCreatedBy(actorId);
        row.setUpdatedBy(actorId);
        assessmentMapper.insert(row);

        // encounter.careLevelId 只同步已生效最新评估：effectiveDate 在未来的评估
        // 标注待生效、不提前变更当前级别（到期后评估查询/计费时同步）；
        // 补录较早生效日的评估不回退当前级别（历史分段计费仍按各自生效日取）。
        syncEncounterCareLevel(encounter, historyOf(encounterId), businessToday(), actorId);
        return row;
    }

    /**
     * 把 encounter 级别同步到已生效最新评估（effectiveDate 不晚于业务日期）。
     * 无已生效评估时不改 encounter（未来评估不得提前生效，入院预期级别保持）；
     * 调用方须在事务内。计费入口（ChargeService）复用同一口径做到期生效。
     */
    void syncEncounterCareLevel(
            InpatientEncounterEntity encounter,
            List<CareLevelAssessmentEntity> history,
            LocalDate today,
            Long actorId
    ) {
        CareLevelAssessmentEntity current = latestEffectiveOnOrBefore(history, today);
        if (current == null || current.getCareLevelId() == null
                || current.getCareLevelId().equals(encounter.getCareLevelId())) {
            return;
        }
        encounter.setCareLevelId(current.getCareLevelId());
        encounter.setUpdatedBy(actorId);
        if (encounterRepository.updateById(encounter) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录版本已变化");
        }
    }

    LocalDate businessToday() {
        return LocalDate.now(clock.withZone(BUSINESS_ZONE));
    }

    /** effectiveDate 晚于业务日期即待生效；无生效日按已生效处理（存量兜底）。 */
    static boolean isPendingEffective(CareLevelAssessmentEntity row, LocalDate today) {
        return row != null && row.getEffectiveDate() != null && row.getEffectiveDate().isAfter(today);
    }

    /**
     * 已生效最新评估：effectiveDate 不晚于 date 者中按 effectiveDate/assessedAt/id 取最大。
     * 与入参顺序无关，ChargeService 按日计费与本服务共用，避免未来评估提前成为当前级别。
     */
    public static CareLevelAssessmentEntity latestEffectiveOnOrBefore(
            List<CareLevelAssessmentEntity> history, LocalDate date) {
        CareLevelAssessmentEntity chosen = null;
        if (history != null) {
            for (CareLevelAssessmentEntity row : history) {
                if (row == null || isPendingEffective(row, date)) {
                    continue;
                }
                if (chosen == null || compareAssessment(row, chosen) > 0) {
                    chosen = row;
                }
            }
        }
        return chosen;
    }

    /** 下一条待生效评估：未来评估中 effectiveDate 最近者，同日取 assessedAt/id 最新。 */
    public static CareLevelAssessmentEntity nextPending(
            List<CareLevelAssessmentEntity> history, LocalDate today) {
        CareLevelAssessmentEntity chosen = null;
        if (history != null) {
            for (CareLevelAssessmentEntity row : history) {
                if (!isPendingEffective(row, today)) {
                    continue;
                }
                if (chosen == null
                        || row.getEffectiveDate().isBefore(chosen.getEffectiveDate())
                        || (row.getEffectiveDate().equals(chosen.getEffectiveDate())
                                && compareAssessment(row, chosen) > 0)) {
                    chosen = row;
                }
            }
        }
        return chosen;
    }

    private static int compareAssessment(CareLevelAssessmentEntity a, CareLevelAssessmentEntity b) {
        int byDate = compareNullable(a.getEffectiveDate(), b.getEffectiveDate());
        if (byDate != 0) {
            return byDate;
        }
        int byAssessed = compareNullable(a.getAssessedAt(), b.getAssessedAt());
        if (byAssessed != 0) {
            return byAssessed;
        }
        return compareNullable(a.getId(), b.getId());
    }

    private static <T extends Comparable<T>> int compareNullable(T a, T b) {
        if (a == b) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        return a.compareTo(b);
    }

    /** 历史按 effectiveDate、assessedAt、id 倒序；首条可能是待生效评估，不等于当前评估。 */
    List<CareLevelAssessmentEntity> historyOf(long encounterId) {
        return assessmentMapper.selectList(new LambdaQueryWrapper<CareLevelAssessmentEntity>()
                .eq(CareLevelAssessmentEntity::getEncounterId, encounterId)
                .orderByDesc(CareLevelAssessmentEntity::getEffectiveDate)
                .orderByDesc(CareLevelAssessmentEntity::getAssessedAt)
                .orderByDesc(CareLevelAssessmentEntity::getId));
    }

    /**
     * 分期默认建议（仅建议，护士可改）：按院内业务日期计住院天数（含入院日），
     * ≤3 天 EARLY（入院初期病情未稳、观察为主），4~10 天 PROGRESSIVE（治疗推进期），
     * >10 天 LATE（恢复/出院准备期）。入院时间缺失时以住院记录创建时间兜底。
     */
    static String suggestedStage(InpatientEncounterEntity encounter, Clock clock) {
        LocalDate today = LocalDate.now(clock.withZone(BUSINESS_ZONE));
        LocalDateTime startUtc = encounter.getAdmissionTime() != null
                ? encounter.getAdmissionTime() : encounter.getCreatedAt();
        if (startUtc == null) {
            return STAGE_EARLY;
        }
        LocalDate admissionDate = startUtc.atZone(ZoneOffset.UTC).withZoneSameInstant(BUSINESS_ZONE).toLocalDate();
        long hospitalDays = ChronoUnit.DAYS.between(admissionDate, today) + 1;
        if (hospitalDays <= 3) {
            return STAGE_EARLY;
        }
        return hospitalDays <= 10 ? STAGE_PROGRESSIVE : STAGE_LATE;
    }

    /**
     * 级别默认建议（仅建议）：以病情等级为主、分期微调——危重特级、重症一级
     * （后期降二级），平稳二级（后期降三级）；字典无对应编码时回退当前级别。
     */
    private String suggestedCareLevelId(InpatientEncounterEntity encounter, String stage) {
        String severity = encounter.getSeverity() == null ? "STABLE" : encounter.getSeverity();
        String code = switch (severity) {
            case "CRITICAL" -> "SPECIAL";
            case "SERIOUS" -> STAGE_LATE.equals(stage) ? "LEVEL_2" : "LEVEL_1";
            default -> STAGE_LATE.equals(stage) ? "LEVEL_3" : "LEVEL_2";
        };
        CareLevelEntity level = careLevelMapper.selectOne(new LambdaQueryWrapper<CareLevelEntity>()
                .eq(CareLevelEntity::getLevelCode, code)
                .eq(CareLevelEntity::getStatus, "ACTIVE")
                .last("LIMIT 1"));
        if (level != null) {
            return text(level.getId());
        }
        return text(encounter.getCareLevelId());
    }

    private CareLevelAssessmentView toView(
            CareLevelAssessmentEntity row,
            Map<Long, String> levelNames,
            Map<Long, String> assessorNames
    ) {
        String levelName = levelNames.computeIfAbsent(row.getCareLevelId(), levelId -> {
            CareLevelEntity level = levelId == null ? null : careLevelMapper.selectById(levelId);
            return level == null ? null : level.getLevelName();
        });
        String assessorName = row.getAssessorId() == null ? null
                : assessorNames.computeIfAbsent(row.getAssessorId(), this::assessorName);
        return new CareLevelAssessmentView(
                text(row.getId()),
                text(row.getEncounterId()),
                text(row.getCareLevelId()),
                levelName,
                row.getStage(),
                row.getBasis(),
                row.getEffectiveDate(),
                text(row.getAssessorId()),
                assessorName,
                row.getAssessedAt() == null ? null : row.getAssessedAt().atOffset(ZoneOffset.UTC),
                isPendingEffective(row, businessToday())
        );
    }

    /** 评估人姓名经 StaffPort 护士档案解析（userId -> nurseId -> 姓名），失败返回 null 不阻断。 */
    private String assessorName(Long assessorUserId) {
        try {
            StaffPort.NurseIdentity identity = staffPort.getNurseByUser(Long.toString(assessorUserId));
            if (identity == null || identity.nurseId() == null) {
                return null;
            }
            StaffPort.NurseBrief nurse = staffPort.getNurse(identity.nurseId());
            return nurse == null || nurse.nurseName() == null || nurse.nurseName().isBlank()
                    ? null : nurse.nurseName();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void assertWardScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        // 护士长 wardIds 未下发：管理本地 ACTIVE 病区（护理评估写入口）
        if (ward != null && com.carelink.inpatient.application.emr.ClinicalAccess
                .canManageLocalWard(actor, ward.getStatus())) {
            return;
        }
        String wardCode = ward == null ? null : ward.getWardCode();
        com.carelink.inpatient.application.emr.ClinicalAccess.assertWardOrResponsible(
                actor, encounter, wardCode, staffPort, "无权访问该病区患者的护理级别评估");
    }

    /** 护理级别汇总只读：护士病区级读放行，评估创建写仍走 assertWardScope。 */
    private void assertWardReadScope(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardRepository.selectById(encounter.getWardId());
        if (ward != null && com.carelink.inpatient.application.emr.ClinicalAccess
                .canReadLocalWard(actor, ward.getStatus())) {
            return;
        }
        String wardCode = ward == null ? null : ward.getWardCode();
        com.carelink.inpatient.application.emr.ClinicalAccess.assertWardReadOrResponsible(
                actor, encounter, wardCode, staffPort, "无权访问该病区患者的护理级别评估");
    }

    private InpatientEncounterEntity requireEncounter(long id) {
        InpatientEncounterEntity encounter = encounterRepository.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientEncounterEntity lockEncounter(long id) {
        InpatientEncounterEntity encounter = encounterRepository.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, id)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private <T> T write(Supplier<T> action) {
        T result = transactionTemplate.execute(status -> action.get());
        if (result == null) {
            throw new IllegalStateException("写事务没有返回结果");
        }
        return result;
    }

    private String canonical(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    static String requireStage(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException("病情分期不能为空");
        }
        String stage = raw.trim().toUpperCase(Locale.ROOT);
        if (!STAGES.contains(stage)) {
            throw new DomainExceptions.ValidationException("请选择有效的病情分期（初期、进展期或晚期）");
        }
        return stage;
    }

    private static String requireBasis(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException("评估依据不能为空");
        }
        String basis = raw.trim();
        if (basis.length() > 500) {
            throw new DomainExceptions.ValidationException("评估依据不能超过 500 字");
        }
        return basis;
    }

    static long requiredId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "格式错误");
        }
    }

    /** 查询同步的操作者留痕：非数字账号不阻断读取，updatedBy 留空。 */
    private static Long actorIdOrNull(AuthenticatedActor actor) {
        try {
            return actorId(actor);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static Long actorId(AuthenticatedActor actor) {
        if (actor == null || actor.userId() == null) {
            return null;
        }
        try {
            return Long.valueOf(actor.userId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("操作者编号必须为数字");
        }
    }

    static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }
}
