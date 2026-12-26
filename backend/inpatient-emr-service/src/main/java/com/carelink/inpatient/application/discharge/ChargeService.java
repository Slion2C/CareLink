package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.carelink.inpatient.application.discharge.DischargeModels.AccountSummary;
import com.carelink.inpatient.application.discharge.DischargeModels.AdjustChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeGenerateResult;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeItem;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeSubmitResult;
import com.carelink.inpatient.application.discharge.DischargeModels.GenerateChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.SubmitChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.VoidChargeRequest;
import com.carelink.inpatient.application.bed.BedModels;
import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.nursing.CareLevelAssessmentService;
import com.carelink.inpatient.application.nursing.NursingServiceCatalog;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PayOrderStatusView;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PayOrderView;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PaymentCreateRequest;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PaymentItem;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelAssessmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelAssessmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientEncounterMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.interfaces.rest.PageResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class ChargeService {

    private static final DateTimeFormatter BATCH_DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final InpatientEncounterMapper encounterMapper;
    private final InpatientDischargeMapper dischargeMapper;
    private final InpatientChargeItemMapper chargeMapper;
    private final WardMapper wardMapper;
    private final BedAssignmentMapper assignmentMapper;
    private final BedMapper bedMapper;
    private final RoomMapper roomMapper;
    private final RoomTypeMapper roomTypeMapper;
    private final CareLevelMapper careLevelMapper;
    private final CareLevelAssessmentMapper careLevelAssessmentMapper;
    private final ExecutionTaskMapper taskMapper;
    private final BillingPort billingPort;
    private final NotificationPort notificationPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
    private final InsuranceSplitService insuranceSplit;
    private final TransactionTemplate transactionTemplate;

    public ChargeService(
            InpatientEncounterMapper encounterMapper,
            InpatientDischargeMapper dischargeMapper,
            InpatientChargeItemMapper chargeMapper,
            WardMapper wardMapper,
            BedAssignmentMapper assignmentMapper,
            BedMapper bedMapper,
            RoomMapper roomMapper,
            RoomTypeMapper roomTypeMapper,
            CareLevelMapper careLevelMapper,
            CareLevelAssessmentMapper careLevelAssessmentMapper,
            ExecutionTaskMapper taskMapper,
            BillingPort billingPort,
            NotificationPort notificationPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
            InsuranceSplitService insuranceSplit,
            PlatformTransactionManager transactionManager
    ) {
        this.encounterMapper = encounterMapper;
        this.dischargeMapper = dischargeMapper;
        this.chargeMapper = chargeMapper;
        this.wardMapper = wardMapper;
        this.assignmentMapper = assignmentMapper;
        this.bedMapper = bedMapper;
        this.roomMapper = roomMapper;
        this.roomTypeMapper = roomTypeMapper;
        this.careLevelMapper = careLevelMapper;
        this.careLevelAssessmentMapper = careLevelAssessmentMapper;
        this.taskMapper = taskMapper;
        this.billingPort = billingPort;
        this.notificationPort = notificationPort;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.insuranceSplit = insuranceSplit;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public PageResult<ChargeItem> list(String encounterId, String status, int page, int size) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        // 服务任务已跳过/取消的费用先作废退费再展示，避免已退服务仍显示待缴。
        // 已出院患者只读查看结算明细：查询不得再同步改账。
        if (DischargeRules.inHospital(encounter.getStatus())) {
            transactionTemplate.executeWithoutResult(
                    tx -> syncServiceTaskRefunds(encounter.getId(), actorIdOrNull(actor)));
        }
        int safePage = Math.max(page, 1);
        int safeSize = size < 1 ? 50 : Math.min(size, 100);
        // 费用按计费日期降序（最新在前）：分页第一页即最新费用，
        // 不再升序截断把 >200 条时的最新费用挡在第一页之外。
        LambdaQueryWrapper<InpatientChargeItemEntity> query = new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getEncounterId, encounter.getId())
                .orderByDesc(InpatientChargeItemEntity::getChargeDate)
                .orderByDesc(InpatientChargeItemEntity::getId);
        if (status != null && !status.isBlank()) {
            query.eq(InpatientChargeItemEntity::getStatus, status.trim());
        }
        Page<InpatientChargeItemEntity> result = chargeMapper.selectPage(new Page<>(safePage, safeSize), query);
        List<ChargeItem> items = result.getRecords().stream()
                .map(row -> toItem(row, encounter.getInsuranceType())).toList();
        return PageResult.of(items, safePage, safeSize, result.getTotal());
    }

    public ChargeGenerateResult generate(String encounterId, String idempotencyKey, GenerateChargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        GenerateChargeRequest body = request == null ? new GenerateChargeRequest(null, null, false) : request;
        DischargeRules.requireDateRange(body.fromDate(), body.toDate());
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        return idempotencyGuard.execute(actor.userId(), "charge.generate", idempotencyKey, json(body), () -> {
            requireInHospital(encounterId);
            return transactionTemplate.execute(status -> generateLocked(encounter.getId(), actor, body));
        });
    }

    public ChargeSubmitResult submit(String encounterId, String idempotencyKey, SubmitChargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        SubmitChargeRequest body = request == null ? new SubmitChargeRequest(List.of(), null) : request;
        long payerId = DischargeRules.requirePayerUserId(body.payerUserId(), actor);
        String payerUserId = Long.toString(payerId);
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        return idempotencyGuard.execute(actor.userId(), "charge.submit", idempotencyKey, json(body), () -> {
            requireInHospital(encounterId);
            assertNotStaffPayer(payerUserId);
            return submitOutsideTransaction(encounter.getId(), actor, payerId, payerUserId, parseIds(body.chargeIds()));
        });
    }

    public AccountSummary account(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        // 已出院患者只读查看账户汇总：查询不得再同步改账。
        if (DischargeRules.inHospital(encounter.getStatus())) {
            transactionTemplate.executeWithoutResult(
                    tx -> syncServiceTaskRefunds(encounter.getId(), actorIdOrNull(actor)));
        }
        List<InpatientChargeItemEntity> rows = chargeMapper.selectList(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getEncounterId, encounter.getId()));
        // 非 VOID 行汇总；存量拆分列为空的行按当前规则即时补算，不写库。
        InsuranceSplitService.Summary summary = insuranceSplit.summarize(rows, encounter.getInsuranceType());
        BigDecimal occurred = summary.occurredAmount();
        BigDecimal settled = summary.settledAmount();
        InpatientDischargeEntity discharge = findDischarge(encounter.getId());
        String settlementStatus = discharge == null || discharge.getSettlementStatus() == null
                ? DischargeRules.UNSETTLED : discharge.getSettlementStatus();
        String payOrderNo = null;
        String payStatus = null;
        String source = "LOCAL";
        if (discharge != null && discharge.getPayOrderNo() != null && !discharge.getPayOrderNo().isBlank()) {
            try {
                PayOrderStatusView remote = callBilling(() -> billingPort.queryPayOrder(discharge.getPayOrderNo()));
                if (remote == null) {
                    throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用");
                }
                payOrderNo = remote.payOrderNo();
                payStatus = remote.status();
                source = "LOCAL_WITH_PAYMENT";
            } catch (RuntimeException ex) {
                // 已出院只读查询：缴费单在公共端已不可查（如演示重启后模拟单丢失）时
                // 仍返回本地结算汇总，缴费状态留空待核实，不让整页汇总不可查；
                // 在院患者保持严格报错，避免掩盖未缴费状态。
                if (!DischargeRules.DISCHARGED.equals(encounter.getStatus())) {
                    throw ex;
                }
                payOrderNo = discharge.getPayOrderNo();
            }
        }
        return new AccountSummary(
                text(encounter.getId()),
                encounter.getInpatientNo(),
                occurred,
                settled,
                occurred.subtract(settled),
                settlementStatus,
                payOrderNo,
                payStatus,
                source,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
                null,
                encounter.getInsuranceType(),
                summary.selfPayAmount(),
                summary.reimbursableAmount(),
                summary.pendingSplitAmount(),
                summary.categories(),
                summary.daily()
        );
    }

    public ChargeItem voidCharge(String chargeId, String idempotencyKey, VoidChargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        VoidChargeRequest body = request == null ? new VoidChargeRequest(null, null) : request;
        DischargeRules.requireReason(body.reason());
        DischargeRules.requireVersion(body.version());
        return idempotencyGuard.execute(actor.userId(), "charge.void", idempotencyKey, json(body), () ->
                transactionTemplate.execute(status -> voidLocked(chargeId, actor, body)));
    }

    public ChargeItem adjust(String chargeId, String idempotencyKey, AdjustChargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        AdjustChargeRequest body = request == null
                ? new AdjustChargeRequest(null, null, null, null, null) : request;
        DischargeRules.requireReason(body.reason());
        DischargeRules.requireVersion(body.version());
        // 入口只要求至少传一个可调字段并校验已传字段本身；缺失字段在 adjustLocked
        // 读到现有行后反算补齐，再做完整勾稽校验。
        DischargeRules.requireAdjustableProvided(body.quantity(), body.unitPrice(), body.amount());
        return idempotencyGuard.execute(actor.userId(), "charge.adjust", idempotencyKey, json(body), () ->
                transactionTemplate.execute(status -> adjustLocked(chargeId, actor, body)));
    }

    private ChargeGenerateResult generateLocked(long encounterId, AuthenticatedActor actor, GenerateChargeRequest body) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterMapper.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        InpatientEncounterEntity encounter = lockEncounter(encounterId);
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以生成日费");
        }
        syncServiceTaskRefunds(encounterId, actorIdOrNull(actor));
        boolean force = Boolean.TRUE.equals(body.forceRecalculate());
        List<BedAssignmentEntity> assignments = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, "ACTIVE", "RELEASED")
                .last("FOR UPDATE"));
        // Phase 4 护理费按日分段：每一天取当日生效评估（effective_date <= day 的最新一条，
        // 同日多条以 assessed_at/id 最新为准）的级别日费，sourceId 用当日级别 id；
        // 无评估记录的日期回退 encounter.careLevelId。已提交/已结算行由 touchDaily
        // 现有逻辑保护不改，未结算行 force 重算按新级别。
        List<CareLevelAssessmentEntity> assessments = careLevelAssessmentMapper.selectList(
                new LambdaQueryWrapper<CareLevelAssessmentEntity>()
                        .eq(CareLevelAssessmentEntity::getEncounterId, encounterId)
                        .orderByAsc(CareLevelAssessmentEntity::getEffectiveDate)
                        .orderByAsc(CareLevelAssessmentEntity::getAssessedAt)
                        .orderByAsc(CareLevelAssessmentEntity::getId));
        // 计费即到期生效点：待生效评估到期后在此同步 encounter 当前级别；
        // 未到期评估不提前同步，其生效日前的护理费回退级别也不得取未来级别。
        CareLevelAssessmentEntity effectiveNow = CareLevelAssessmentService.latestEffectiveOnOrBefore(
                assessments, LocalDate.now(clock.withZone(DischargeRules.BUSINESS_ZONE)));
        if (effectiveNow != null && effectiveNow.getCareLevelId() != null
                && !effectiveNow.getCareLevelId().equals(encounter.getCareLevelId())) {
            encounter.setCareLevelId(effectiveNow.getCareLevelId());
            encounter.setUpdatedBy(actorIdOrNull(actor));
            if (encounterMapper.updateById(encounter) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录版本已变化");
            }
        }
        Map<Long, BigDecimal> careFeeByLevel = new java.util.HashMap<>();
        int generated = 0;
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        List<ChargeItem> items = new ArrayList<>();
        LocalDateTime now = now();
        long actorId = actorId(actor);
        for (LocalDate day = body.fromDate(); !day.isAfter(body.toDate()); day = day.plusDays(1)) {
            BedFee bedFee = bedFeeForDay(assignments, day);
            if (bedFee != null) {
                ChargeTouch touch = touchDaily(encounter, actorId, now, day, force,
                        DischargeRules.bedChargeKey(encounterId, day), DischargeRules.BED_DAILY, bedFee.bedId(),
                        "BED", "床位费", bedFee.dailyFee());
                if (touch.changed()) {
                    generated++;
                    total = total.add(touch.amount());
                    items.add(toItem(touch.row(), encounter.getInsuranceType()));
                }
            }
            Long dayCareLevelId = careLevelForDay(assessments, day, encounter.getCareLevelId());
            BigDecimal careFee = dayCareLevelId == null ? null
                    : careFeeByLevel.computeIfAbsent(dayCareLevelId, this::lookupCareFee);
            if (careFee != null) {
                ChargeTouch touch = touchDaily(encounter, actorId, now, day, force,
                        DischargeRules.careChargeKey(encounterId, day), DischargeRules.CARE_DAILY, dayCareLevelId,
                        "CARE", "护理费", careFee);
                if (touch.changed()) {
                    generated++;
                    total = total.add(touch.amount());
                    items.add(toItem(touch.row(), encounter.getInsuranceType()));
                }
            }
        }
        return new ChargeGenerateResult(
                text(encounterId),
                generated,
                total,
                items,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)
        );
    }

    /**
     * 服务推荐任务未执行退费同步（问题 2）：任务 SKIPPED/CANCELLED/PATIENT_REFUSED
     * 时其服务费用按 Phase 5 口径处理——UNBILLED 作废（VOID 不删行、汇总不计），
     * 已提交/已结算不自动退、仅记录待人工（ChargeVoidPolicy）。
     * 护理任务状态变更不在本服务事务内，故在费用列表/账户/生成/提交结算入口
     * 同步，保证展示与结算前必退；重复同步幂等（VOID 行不再处理）。
     * 调用方须在事务内。
     */
    private void syncServiceTaskRefunds(long encounterId, Long actorId) {
        List<InpatientChargeItemEntity> charges = chargeMapper.selectList(
                new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getEncounterId, encounterId)
                        .eq(InpatientChargeItemEntity::getSourceType, NursingServiceCatalog.CHARGE_SOURCE_TYPE)
                        .ne(InpatientChargeItemEntity::getStatus, DischargeRules.VOID)
                        .last("FOR UPDATE"));
        if (charges == null || charges.isEmpty()) {
            return;
        }
        List<Long> taskIds = charges.stream()
                .map(InpatientChargeItemEntity::getSourceId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (taskIds.isEmpty()) {
            return;
        }
        List<ExecutionTaskEntity> tasks = taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
                .in(ExecutionTaskEntity::getId, taskIds));
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        Map<Long, String> statusByTask = new java.util.HashMap<>();
        for (ExecutionTaskEntity task : tasks) {
            statusByTask.put(task.getId(), task.getStatus());
        }
        for (InpatientChargeItemEntity charge : charges) {
            String taskStatus = statusByTask.get(charge.getSourceId());
            String reason = switch (taskStatus == null ? "" : taskStatus) {
                case "SKIPPED" -> "护理任务跳过未执行，作废该次服务费用";
                case "CANCELLED" -> "护理任务已取消，作废该次服务费用";
                case "PATIENT_REFUSED" -> "患者拒绝该次服务，作废该次服务费用";
                default -> null;
            };
            if (reason == null) {
                continue;
            }
            if (ChargeVoidPolicy.apply(charge, reason, actorId) != ChargeVoidPolicy.Outcome.UNCHANGED) {
                touch(charge);
            }
        }
    }

    private ChargeTouch touchDaily(
            InpatientEncounterEntity encounter,
            long actorId,
            LocalDateTime now,
            LocalDate day,
            boolean force,
            String chargeKey,
            String sourceType,
            Long sourceId,
            String itemCode,
            String itemName,
            BigDecimal dailyFee
    ) {
        BigDecimal price = DischargeRules.money(dailyFee);
        InpatientChargeItemEntity existing = chargeMapper.selectByChargeKeyForUpdate(chargeKey);
        if (existing == null) {
            InpatientChargeItemEntity row = new InpatientChargeItemEntity();
            row.setVersion(0);
            row.setChargeKey(chargeKey);
            row.setEncounterId(encounter.getId());
            row.setSourceType(sourceType);
            row.setSourceId(sourceId);
            row.setItemCode(itemCode);
            row.setItemName(itemName);
            row.setQuantity(DischargeRules.ONE_DAY);
            row.setUnit(DischargeRules.UNIT_DAY);
            row.setUnitPrice(price);
            row.setAmount(price);
            row.setChargeDate(day);
            row.setStatus(DischargeRules.UNBILLED);
            // 目录分类 + 医保拆分：床位费取房型 dailyFee、护理费取护理等级 dailyFee（种子价）。
            insuranceSplit.apply(row, encounter.getInsuranceType(),
                    ChargeCatalog.classify(sourceType, itemCode, null));
            row.setCreatedBy(actorId);
            row.setUpdatedBy(actorId);
            chargeMapper.insert(row);
            return new ChargeTouch(true, price, row);
        }
        boolean voided = DischargeRules.VOID.equals(existing.getStatus());
        // 非 force 的常规生成不触碰已存在行，尤其不复活被故意作废的日费；
        // 已提交/已结算行即使 force 也不改。charge_key 唯一，恢复只能原行复活。
        if (!force || (!DischargeRules.UNBILLED.equals(existing.getStatus()) && !voided)) {
            return new ChargeTouch(false, BigDecimal.ZERO.setScale(2), existing);
        }
        if (voided) {
            // force 重生成恢复作废行：回未结算并清掉作废/结算/缴费残留字段，
            // 否则汇总仍排除该行或残留批次号污染后续提交。
            existing.setStatus(DischargeRules.UNBILLED);
            existing.setVoidReason(null);
            existing.setSettlementNo(null);
            existing.setPayOrderNo(null);
            existing.setExternalBatchNo(null);
            existing.setSubmittedAt(null);
            existing.setSettledAt(null);
        }
        existing.setSourceType(sourceType);
        existing.setSourceId(sourceId);
        existing.setItemCode(itemCode);
        existing.setItemName(itemName);
        existing.setUnit(DischargeRules.UNIT_DAY);
        existing.setChargeDate(day);
        existing.setUnitPrice(price);
        existing.setAmount(price);
        existing.setQuantity(DischargeRules.ONE_DAY);
        insuranceSplit.apply(existing, encounter.getInsuranceType(),
                ChargeCatalog.classify(sourceType, itemCode, null));
        existing.setUpdatedBy(actorId);
        // version 乐观锁：updateById 带 @Version 条件，冲突抛版本冲突。
        touch(existing);
        return new ChargeTouch(true, price, existing);
    }

    private ChargeSubmitResult submitOutsideTransaction(
            long encounterId,
            AuthenticatedActor actor,
            long payerId,
            String payerUserId,
            List<Long> requestedIds
    ) {
        SubmitPrep prep = transactionTemplate.execute(status -> prepareSubmit(encounterId, actor, payerId, payerUserId, requestedIds));
        if (prep == null) {
            throw new DomainExceptions.StateConflictException("费用提交没有完成");
        }
        if (prep.zero() || (prep.payOrderNo() != null && !prep.payOrderNo().isBlank())) {
            return prep.result();
        }
        PayOrderView pay;
        try {
            // payment() 的本地校验（来源映射/金额勾稽）与缴费端确定性拒绝都属
            // 「缴费单确定未建成」：回退批次到未提交，费用可作废/修正后重提，
            // 不让已提交批次永久卡死出院（高危 1 死锁恢复路径）。
            // 外部服务不可用（结果不确定）不回退：保留批次号与幂等键重试，
            // 避免缴费端已建单时换批次重复建单。
            pay = callBilling(() -> billingPort.createPayOrder(prep.payment(), IdempotencyKeys.fit(prep.batchNo())));
        } catch (DomainExceptions.ValidationException ex) {
            rollbackSubmittedBatch(prep.encounterId(), prep.batchNo(), actor);
            throw ex;
        }
        if (pay == null || pay.payOrderNo() == null || pay.payOrderNo().isBlank()) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用");
        }
        // 回填撞 uk_discharge_pay_order_no（缴费端返回的单号已被其他结算
        // 记录占用）转 409/50005 业务冲突，不以 500 暴露唯一键异常；事务
        // 已回滚，批次保持已提交可核查后重提。
        PersistenceFailures.run(
                () -> transactionTemplate.executeWithoutResult(
                        status -> backfillPayOrder(prep.encounterId(), prep.batchNo(), pay.payOrderNo(), actor)),
                "缴费单号已被其他结算记录占用，结算未完成，请刷新后重试");
        notifySettlement(payerUserId, prep);
        return new ChargeSubmitResult(
                text(prep.encounterId()),
                prep.batchNo(),
                prep.count(),
                prep.total(),
                DischargeRules.SUBMITTED,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
                pay.payOrderNo(),
                prep.batchNo()
        );
    }

    private SubmitPrep prepareSubmit(long encounterId, AuthenticatedActor actor, long payerId, String payerUserId, List<Long> requestedIds) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterMapper.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        InpatientEncounterEntity encounter = lockEncounter(encounterId);
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以提交结算");
        }
        InpatientDischargeEntity discharge = lockDischarge(encounterId);
        if (discharge == null || DischargeRules.COMPLETED.equals(discharge.getStatus()) || DischargeRules.CANCELLED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("提交结算前必须先发起且未完成的出院流程");
        }
        // 提交结算前最后同步：已跳过/取消的服务费用作废，不进结算批次。
        syncServiceTaskRefunds(encounterId, actorIdOrNull(actor));
        List<InpatientChargeItemEntity> rows = chargeMapper.selectByEncounterForUpdate(encounterId);
        if (discharge.getSettlementNo() != null && !discharge.getSettlementNo().isBlank()) {
            return replayPrep(encounter, discharge, rows, payerId, payerUserId, requestedIds);
        }
        List<InpatientChargeItemEntity> unbilled = rows.stream()
                .filter(row -> DischargeRules.UNBILLED.equals(row.getStatus()))
                .toList();
        if (!requestedIds.isEmpty()) {
            Set<Long> wanted = new HashSet<>(requestedIds);
            if (wanted.size() != requestedIds.size()) {
                throw new DomainExceptions.ValidationException("费用编号不能重复");
            }
            Set<Long> have = new HashSet<>();
            for (InpatientChargeItemEntity row : unbilled) {
                have.add(row.getId());
            }
            if (!wanted.equals(have)) {
                throw new DomainExceptions.ValidationException("提交的费用必须且只能覆盖全部未结算费用");
            }
        }
        BigDecimal total = DischargeRules.sum(unbilled);
        String batchNo = nextBatchNo();
        LocalDateTime now = now();
        long actorId = actorId(actor);
        if (total.signum() == 0) {
            for (InpatientChargeItemEntity row : unbilled) {
                row.setStatus(DischargeRules.SETTLED);
                row.setSettlementNo(batchNo);
                row.setSettledAt(now);
                row.setUpdatedBy(actorId);
                touch(row);
            }
            discharge.setSettlementNo(batchNo);
            discharge.setPayerUserId(payerId);
            discharge.setSettlementAmount(BigDecimal.ZERO.setScale(2));
            discharge.setSettlementStatus(DischargeRules.SETTLED);
            discharge.setPayOrderNo(null);
            discharge.setSettledAt(now);
            discharge.setStatus(DischargeRules.SETTLEMENT_PENDING);
            discharge.setUpdatedBy(actorId);
            touch(discharge);
            return SubmitPrep.zero(encounter, payerUserId, batchNo, unbilled.size(), BigDecimal.ZERO.setScale(2));
        }
        // 标记已提交前先校验每行费用来源可映射到缴费类型：未知来源在事务内
        // 直接失败、费用保持未提交可作废修正，不再提交后建单失败死锁出院。
        for (InpatientChargeItemEntity row : unbilled) {
            if (row.getAmount() != null && row.getAmount().signum() > 0) {
                BillingPort.mapSourceTypeToPayItemType(row.getSourceType());
            }
        }
        for (InpatientChargeItemEntity row : unbilled) {
            row.setStatus(DischargeRules.SUBMITTED);
            row.setSettlementNo(batchNo);
            row.setSubmittedAt(now);
            row.setUpdatedBy(actorId);
            touch(row);
        }
        discharge.setSettlementNo(batchNo);
        discharge.setPayerUserId(payerId);
        discharge.setSettlementAmount(total);
        discharge.setSettlementStatus(DischargeRules.SETTLING);
        discharge.setStatus(DischargeRules.SETTLEMENT_PENDING);
        discharge.setUpdatedBy(actorId);
        touch(discharge);
        return SubmitPrep.fresh(encounter, payerUserId, batchNo, total, unbilled);
    }

    private SubmitPrep replayPrep(
            InpatientEncounterEntity encounter,
            InpatientDischargeEntity discharge,
            List<InpatientChargeItemEntity> rows,
            long payerId,
            String payerUserId,
            List<Long> requestedIds
    ) {
        List<InpatientChargeItemEntity> freshUnbilled = rows.stream()
                .filter(row -> DischargeRules.UNBILLED.equals(row.getStatus()))
                .toList();
        if (!freshUnbilled.isEmpty()) {
            throw new DomainExceptions.StateConflictException("已有结算批次，不能并入新的未结算费用");
        }
        if (requestedIds.size() != new HashSet<>(requestedIds).size()) {
            throw new DomainExceptions.IdempotencyConflictException("费用编号不能重复");
        }
        if (!Objects.equals(discharge.getPayerUserId(), payerId)) {
            throw new DomainExceptions.IdempotencyConflictException("同一结算批次的付款账号不一致");
        }
        List<InpatientChargeItemEntity> batch = rows.stream()
                .filter(row -> discharge.getSettlementNo().equals(row.getSettlementNo()))
                .filter(row -> !DischargeRules.VOID.equals(row.getStatus()))
                .toList();
        if (!requestedIds.isEmpty()) {
            Set<Long> wanted = new HashSet<>(requestedIds);
            Set<Long> have = new HashSet<>();
            for (InpatientChargeItemEntity row : batch) {
                have.add(row.getId());
            }
            if (!wanted.equals(have)) {
                throw new DomainExceptions.IdempotencyConflictException("同一结算批次的费用集合不一致");
            }
        }
        BigDecimal total = discharge.getSettlementAmount() == null
                ? BigDecimal.ZERO.setScale(2) : DischargeRules.money(discharge.getSettlementAmount());
        if (total.signum() == 0) {
            return SubmitPrep.zero(encounter, payerUserId, discharge.getSettlementNo(), batch.size(), total);
        }
        return SubmitPrep.replay(encounter, payerUserId, discharge.getSettlementNo(), discharge.getPayOrderNo(), total, batch);
    }

    private void backfillPayOrder(long encounterId, String batchNo, String payOrderNo, AuthenticatedActor actor) {
        sqlSession.clearCache();
        InpatientEncounterEntity preview = encounterMapper.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            lockWard(preview.getWardId());
        }
        lockEncounter(encounterId);
        InpatientDischargeEntity discharge = lockDischarge(encounterId);
        if (discharge == null || !batchNo.equals(discharge.getSettlementNo())
                || !DischargeRules.SETTLEMENT_PENDING.equals(discharge.getStatus())
                || !DischargeRules.SETTLING.equals(discharge.getSettlementStatus())
                || DischargeRules.CANCELLED.equals(discharge.getStatus())
                || DischargeRules.COMPLETED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("结算批次已变化，不能回写缴费单");
        }
        List<InpatientChargeItemEntity> rows = chargeMapper.selectByEncounterForUpdate(encounterId);
        boolean batchStillSubmitted = false;
        for (InpatientChargeItemEntity row : rows) {
            if (!batchNo.equals(row.getSettlementNo())) {
                continue;
            }
            if (!DischargeRules.SUBMITTED.equals(row.getStatus())) {
                throw new DomainExceptions.StateConflictException("批次费用已不是已提交状态，不能回写缴费单");
            }
            batchStillSubmitted = true;
        }
        if (!batchStillSubmitted) {
            throw new DomainExceptions.StateConflictException("批次费用已不是已提交状态，不能回写缴费单");
        }
        long actorId = actorId(actor);
        if (discharge.getPayOrderNo() == null || discharge.getPayOrderNo().isBlank()) {
            discharge.setPayOrderNo(payOrderNo);
            discharge.setUpdatedBy(actorId);
            touch(discharge);
        }
        for (InpatientChargeItemEntity row : rows) {
            if (batchNo.equals(row.getSettlementNo()) && (row.getPayOrderNo() == null || row.getPayOrderNo().isBlank())) {
                row.setPayOrderNo(payOrderNo);
                row.setUpdatedBy(actorId);
                touch(row);
            }
        }
    }

    /**
     * 结算建单确定性失败的恢复路径：批次费用回退未提交、出院流程回退未结算，
     * 费用可作废/修正后重新提交，不再因已提交不可作废而死锁出院。
     * 仅当批次仍为当前批次、尚未回写缴费单时执行；状态已变化则不回退，
     * 避免覆盖并发的成功结算。回退本身失败不掩盖原始建单失败原因。
     */
    private void rollbackSubmittedBatch(long encounterId, String batchNo, AuthenticatedActor actor) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                sqlSession.clearCache();
                InpatientEncounterEntity preview = encounterMapper.selectById(encounterId);
                if (preview != null && preview.getWardId() != null) {
                    lockWard(preview.getWardId());
                }
                lockEncounter(encounterId);
                InpatientDischargeEntity discharge = lockDischarge(encounterId);
                if (discharge == null || !batchNo.equals(discharge.getSettlementNo())
                        || !DischargeRules.SETTLEMENT_PENDING.equals(discharge.getStatus())
                        || !DischargeRules.SETTLING.equals(discharge.getSettlementStatus())
                        || (discharge.getPayOrderNo() != null && !discharge.getPayOrderNo().isBlank())) {
                    return;
                }
                long actorId = actorId(actor);
                for (InpatientChargeItemEntity row : chargeMapper.selectByEncounterForUpdate(encounterId)) {
                    if (!batchNo.equals(row.getSettlementNo())
                            || !DischargeRules.SUBMITTED.equals(row.getStatus())) {
                        continue;
                    }
                    row.setStatus(DischargeRules.UNBILLED);
                    row.setSettlementNo(null);
                    row.setPayOrderNo(null);
                    row.setSubmittedAt(null);
                    row.setUpdatedBy(actorId);
                    touch(row);
                }
                discharge.setSettlementNo(null);
                discharge.setPayOrderNo(null);
                discharge.setPayerUserId(null);
                discharge.setSettlementAmount(null);
                discharge.setSettledAt(null);
                discharge.setSettlementStatus(DischargeRules.UNSETTLED);
                // D-11 结算建单回退回小结准备态（状态机 SUMMARY_PENDING），不再回 PLANNED。
                discharge.setStatus(DischargeRules.SUMMARY_PENDING);
                discharge.setUpdatedBy(actorId);
                touch(discharge);
            });
        } catch (RuntimeException ignored) {
            // 回退失败时保留原批次，原始校验失败仍向上抛出供定位。
        }
    }

    private void notifySettlement(String payerUserId, SubmitPrep prep) {
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("inpatientNo", prep.inpatientNo());
            params.put("batchNo", prep.batchNo());
            params.put("amount", prep.total().toPlainString());
            notificationPort.sendBatch(
                    List.of(payerUserId),
                    NotificationPort.TEMPLATE_INPATIENT_SETTLEMENT,
                    params,
                    BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT,
                    prep.batchNo()
            );
        } catch (RuntimeException ignored) {
            // 站内通知失败不影响已建缴费单。
        }
    }

    /** 已出院患者结算明细只读：调整/作废在服务端拒绝，不只靠前端隐藏入口。 */
    private void requireChargeMutable(InpatientEncounterEntity encounter, String action) {
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException(
                    "患者已出院，结算明细只读，不能" + action + "费用");
        }
    }

    private ChargeItem voidLocked(String chargeId, AuthenticatedActor actor, VoidChargeRequest body) {
        sqlSession.clearCache();
        InpatientChargeItemEntity peek = chargeMapper.selectById(parse(chargeId, "费用编号"));
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("费用项不存在");
        }
        if (peek.getEncounterId() != null) {
            InpatientEncounterEntity preview = encounterMapper.selectById(peek.getEncounterId());
            if (preview != null && preview.getWardId() != null) {
                lockWard(preview.getWardId());
            }
        }
        InpatientEncounterEntity encounter = lockEncounter(peek.getEncounterId());
        assertWard(actor, encounter);
        requireChargeMutable(encounter, "作废");
        InpatientChargeItemEntity row = lockCharge(chargeId);
        if (!Objects.equals(row.getEncounterId(), peek.getEncounterId())) {
            throw new DomainExceptions.StateConflictException("费用所属住院已变化");
        }
        if (!DischargeRules.UNBILLED.equals(row.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有未提交费用可以作废");
        }
        if (!Objects.equals(row.getVersion(), body.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("费用版本已变化");
        }
        row.setStatus(DischargeRules.VOID);
        row.setVoidReason(body.reason().trim());
        // 作废只改状态不物理删除；拆分金额清零标 VOID（applyForRow 对 VOID 行清零，
        // 不按原金额重算），汇总时 VOID 行不计入。
        insuranceSplit.applyForRow(row, encounter.getInsuranceType());
        row.setUpdatedBy(actorId(actor));
        touch(row);
        return toItem(row, encounter.getInsuranceType());
    }

    private ChargeItem adjustLocked(String chargeId, AuthenticatedActor actor, AdjustChargeRequest body) {
        sqlSession.clearCache();
        InpatientChargeItemEntity peek = chargeMapper.selectById(parse(chargeId, "费用编号"));
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("费用项不存在");
        }
        if (peek.getEncounterId() != null) {
            InpatientEncounterEntity preview = encounterMapper.selectById(peek.getEncounterId());
            if (preview != null && preview.getWardId() != null) {
                lockWard(preview.getWardId());
            }
        }
        InpatientEncounterEntity encounter = lockEncounter(peek.getEncounterId());
        assertWard(actor, encounter);
        requireChargeMutable(encounter, "调整");
        InpatientChargeItemEntity row = lockCharge(chargeId);
        if (!Objects.equals(row.getEncounterId(), peek.getEncounterId())) {
            throw new DomainExceptions.StateConflictException("费用所属住院已变化");
        }
        if (!DischargeRules.UNBILLED.equals(row.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有未提交费用可以调整");
        }
        if (!Objects.equals(row.getVersion(), body.version())) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("费用版本已变化");
        }
        AdjustValues values = resolveAdjustValues(row, body);
        row.setQuantity(values.quantity());
        row.setUnitPrice(values.unitPrice());
        row.setAmount(DischargeRules.money(values.amount()));
        // 金额调整后按当前医保类型与目录分类重算拆分。
        insuranceSplit.applyForRow(row, encounter.getInsuranceType());
        row.setUpdatedBy(actorId(actor));
        touch(row);
        return toItem(chargeMapper.selectById(row.getId()), encounter.getInsuranceType());
    }

    /**
     * 费用调整三值补齐：只传一个时其余按现有行取值/反算，只传两个时反算第三个，
     * 三个都传走严格勾稽（requireAdjustable）。反算单价/数量有精度上限，
     * 与金额差超过一分时拒绝并提示同时传，避免静默改掉调用方给的金额。
     */
    private AdjustValues resolveAdjustValues(InpatientChargeItemEntity row, AdjustChargeRequest body) {
        DischargeRules.requireAdjustableProvided(body.quantity(), body.unitPrice(), body.amount());
        BigDecimal quantity = body.quantity() != null ? body.quantity() : row.getQuantity();
        BigDecimal unitPrice = body.unitPrice() != null ? body.unitPrice() : row.getUnitPrice();
        BigDecimal amount = body.amount();

        if (body.quantity() != null && body.unitPrice() != null && body.amount() != null) {
            DischargeRules.requireAdjustable(quantity, unitPrice, amount);
            return new AdjustValues(quantity, unitPrice, amount);
        }
        if (amount == null) {
            // 只传 quantity / unitPrice（或两者）：按补齐后的单价×数量算金额。
            if (quantity == null || quantity.signum() <= 0) {
                throw new DomainExceptions.ValidationException("现有费用数量无效，请同时传 quantity");
            }
            if (unitPrice == null || unitPrice.signum() < 0) {
                throw new DomainExceptions.ValidationException("现有费用单价无效，请同时传 unitPrice");
            }
            amount = unitPrice.multiply(quantity).setScale(2, RoundingMode.HALF_UP);
            DischargeRules.requireAdjustable(quantity, unitPrice, amount);
            return new AdjustValues(quantity, unitPrice, amount);
        }
        if (body.unitPrice() == null) {
            // 传了 amount 未传 unitPrice：按数量（传入或现有）反算单价到分。
            if (quantity == null || quantity.signum() <= 0) {
                throw new DomainExceptions.ValidationException("现有费用数量无效，请同时传 quantity 与 amount");
            }
            unitPrice = amount.divide(quantity, 2, RoundingMode.HALF_UP);
            DischargeRules.requireAdjustableValues(quantity, unitPrice, amount);
            BigDecimal product = unitPrice.multiply(quantity).setScale(2, RoundingMode.HALF_UP);
            if (product.subtract(amount).abs().compareTo(new BigDecimal("0.01")) > 0) {
                throw new DomainExceptions.ValidationException(
                        "金额无法按数量反算单价（单价乘数量与金额差超过 0.01），请同时传 unitPrice 与 amount");
            }
            return new AdjustValues(quantity, unitPrice, amount);
        }
        // 传了 amount 与 unitPrice 未传 quantity：反算数量到三位小数。
        if (unitPrice.signum() == 0) {
            if (amount.signum() != 0) {
                throw new DomainExceptions.ValidationException("单价为 0 时无法按金额反算数量，请同时传 quantity");
            }
            quantity = row.getQuantity();
            if (quantity == null || quantity.signum() <= 0) {
                throw new DomainExceptions.ValidationException("现有费用数量无效，请同时传 quantity");
            }
        } else {
            quantity = amount.divide(unitPrice, 3, RoundingMode.HALF_UP);
            BigDecimal product = unitPrice.multiply(quantity).setScale(2, RoundingMode.HALF_UP);
            if (product.subtract(amount).abs().compareTo(new BigDecimal("0.01")) > 0) {
                throw new DomainExceptions.ValidationException(
                        "金额无法按单价反算数量（单价乘数量与金额差超过 0.01），请同时传 quantity 与 amount");
            }
        }
        DischargeRules.requireAdjustableValues(quantity, unitPrice, amount);
        return new AdjustValues(quantity, unitPrice, amount);
    }

    private record AdjustValues(BigDecimal quantity, BigDecimal unitPrice, BigDecimal amount) {
    }

    private void assertNotStaffPayer(String payerUserId) {
        try {
            rejectStaffPayer(payerUserId);
        } catch (com.carelink.inpatient.domain.exception.InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("医护目录服务不可用", ex);
        }
    }

    private void rejectStaffPayer(String payerUserId) {
        try {
            staffPort.getDoctorByUser(payerUserId);
            throw new DomainExceptions.AccessDeniedForResourceException("不能使用医护登录账号代付住院费用");
        } catch (DomainExceptions.ResourceNotFoundException ignored) {
            // 没有医生档案才继续检查护士。
        }
        try {
            staffPort.getNurseByUser(payerUserId);
            throw new DomainExceptions.AccessDeniedForResourceException("不能使用医护登录账号代付住院费用");
        } catch (DomainExceptions.ResourceNotFoundException ignored) {
            // 患者或授权代办账号不在医护目录中。
        }
    }

    private BedFee bedFeeForDay(List<BedAssignmentEntity> assignments, LocalDate day) {
        LocalDateTime dayStart = day.atStartOfDay(DischargeRules.BUSINESS_ZONE).toInstant().atZone(ZoneOffset.UTC).toLocalDateTime();
        LocalDateTime dayEnd = day.plusDays(1).atStartOfDay(DischargeRules.BUSINESS_ZONE).toInstant().atZone(ZoneOffset.UTC).toLocalDateTime();
        BedAssignmentEntity chosen = null;
        for (BedAssignmentEntity assignment : assignments) {
            LocalDateTime start = assignment.getStartedAt() != null ? assignment.getStartedAt() : assignment.getCreatedAt();
            LocalDateTime end = assignment.getEndedAt();
            boolean overlaps = (start == null || start.isBefore(dayEnd)) && (end == null || end.isAfter(dayStart));
            if (!overlaps) {
                continue;
            }
            if (chosen == null || laterAssignment(assignment, chosen)) {
                chosen = assignment;
            }
        }
        if (chosen == null || chosen.getBedId() == null) {
            return null;
        }
        BedEntity bed = bedMapper.selectById(chosen.getBedId());
        if (bed == null) {
            return null;
        }
        // 床位费取价（问题 5）：临时加床优先按创建时定价 dailyFee 计费，
        // 不再一律取所在病房房型标准价（如单人间 ¥200/日）；dailyFee 为空
        // （无标记）或正式床回退房型标准价。口径见 BedModels.TemporaryBedFee。
        boolean addedBed = bed.getAddedBed() != null && bed.getAddedBed() != 0;
        BigDecimal temporaryFee = addedBed
                ? BedModels.TemporaryBedFee.feeOf(bed.getRemark()) : null;
        if (temporaryFee != null) {
            return new BedFee(bed.getId(), temporaryFee);
        }
        if (bed.getRoomId() == null) {
            return null;
        }
        RoomEntity room = roomMapper.selectById(bed.getRoomId());
        if (room == null || room.getRoomTypeId() == null) {
            return null;
        }
        RoomTypeEntity roomType = roomTypeMapper.selectById(room.getRoomTypeId());
        if (roomType == null || roomType.getDailyFee() == null) {
            return null;
        }
        return new BedFee(bed.getId(), roomType.getDailyFee());
    }

    private static boolean laterAssignment(BedAssignmentEntity candidate, BedAssignmentEntity current) {
        LocalDateTime candidateStart = candidate.getStartedAt() != null ? candidate.getStartedAt() : candidate.getCreatedAt();
        LocalDateTime currentStart = current.getStartedAt() != null ? current.getStartedAt() : current.getCreatedAt();
        if (candidateStart == null) {
            return false;
        }
        if (currentStart == null || candidateStart.isAfter(currentStart)) {
            return true;
        }
        if (candidateStart.isBefore(currentStart)) {
            return false;
        }
        return candidate.getId() != null && current.getId() != null && candidate.getId() > current.getId();
    }

    /** 当日生效护理级别：评估按 effectiveDate/assessedAt/id 升序，取 effectiveDate <= day 的最后一条。 */
    private static Long careLevelForDay(
            List<CareLevelAssessmentEntity> assessments,
            LocalDate day,
            Long fallbackCareLevelId
    ) {
        Long chosen = null;
        for (CareLevelAssessmentEntity assessment : assessments) {
            if (assessment.getEffectiveDate() != null && !assessment.getEffectiveDate().isAfter(day)) {
                chosen = assessment.getCareLevelId();
            } else {
                break;
            }
        }
        return chosen == null ? fallbackCareLevelId : chosen;
    }

    private BigDecimal lookupCareFee(Long careLevelId) {
        if (careLevelId == null) {
            return null;
        }
        CareLevelEntity level = careLevelMapper.selectById(careLevelId);
        return level == null ? null : level.getDailyFee();
    }

    private InpatientEncounterEntity requireEncounter(String encounterId) {
        long id = parse(encounterId, "住院编号");
        InpatientEncounterEntity encounter = encounterMapper.selectById(id);
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientEncounterEntity requireInHospital(String encounterId) {
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以办理费用");
        }
        return encounter;
    }

    private void lockWard(long wardId) {
        wardMapper.selectOne(new LambdaQueryWrapper<WardEntity>()
                .eq(WardEntity::getId, wardId)
                .last("FOR UPDATE"));
    }

    private <T> T callBilling(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (com.carelink.inpatient.domain.exception.InpatientException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用", ex);
        }
    }

    private InpatientEncounterEntity lockEncounter(long encounterId) {
        InpatientEncounterEntity encounter = encounterMapper.selectOne(new LambdaQueryWrapper<InpatientEncounterEntity>()
                .eq(InpatientEncounterEntity::getId, encounterId)
                .last("FOR UPDATE"));
        if (encounter == null) {
            throw new DomainExceptions.ResourceNotFoundException("住院记录不存在");
        }
        return encounter;
    }

    private InpatientDischargeEntity lockDischarge(long encounterId) {
        return dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                .last("FOR UPDATE"));
    }

    private InpatientDischargeEntity findDischarge(long encounterId) {
        return dischargeMapper.selectOne(new LambdaQueryWrapper<InpatientDischargeEntity>()
                .eq(InpatientDischargeEntity::getEncounterId, encounterId)
                .last("LIMIT 1"));
    }

    private InpatientChargeItemEntity lockCharge(String chargeId) {
        InpatientChargeItemEntity row = chargeMapper.selectByIdForUpdate(parse(chargeId, "费用编号"));
        if (row == null) {
            throw new DomainExceptions.ResourceNotFoundException("费用项不存在");
        }
        return row;
    }

    private void assertWard(AuthenticatedActor actor, InpatientEncounterEntity encounter) {
        WardEntity ward = encounter.getWardId() == null ? null : wardMapper.selectById(encounter.getWardId());
        String wardCode = ward == null ? null : ward.getWardCode();
        String wardId = encounter.getWardId() == null ? null : Long.toString(encounter.getWardId());
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if ((wardCode != null && actor.canAccessWard(wardCode)) || (wardId != null && actor.canAccessWard(wardId))) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权访问该病区的住院费用");
    }

    private void touch(InpatientChargeItemEntity row) {
        if (chargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("费用版本已变化");
        }
    }

    private void touch(InpatientDischargeEntity row) {
        if (dischargeMapper.updateById(row) != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict("出院流程版本已变化");
        }
    }

    private ChargeItem toItem(InpatientChargeItemEntity row, String insuranceType) {
        // 存量拆分列为空时即时补算，保证旧数据展示与汇总口径一致（不写库）。
        InsuranceSplitService.Resolved resolved = insuranceSplit.resolve(row, insuranceType);
        InsuranceSplitService.Split split = resolved.split();
        return new ChargeItem(
                text(row.getId()),
                text(row.getEncounterId()),
                row.getChargeKey(),
                row.getSourceType(),
                text(row.getSourceId()),
                row.getItemCode(),
                row.getItemName(),
                row.getQuantity(),
                row.getUnit(),
                row.getUnitPrice(),
                row.getAmount(),
                row.getChargeDate(),
                row.getStatus(),
                row.getSettlementNo(),
                row.getPayOrderNo(),
                row.getVoidReason(),
                split.selfPayFlag(),
                split.reimbursableFlag(),
                row.getVersion(),
                resolved.category().name(),
                resolved.category().label(),
                split.selfPayAmount(),
                split.reimbursableAmount(),
                insuranceType,
                split.splitStatus(),
                split.splitRuleSource()
        );
    }

    private String nextBatchNo() {
        String day = LocalDate.now(clock.withZone(DischargeRules.BUSINESS_ZONE)).format(BATCH_DAY);
        return "SET" + day + IdWorker.getIdStr();
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private long actorId(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException("操作者编号必须为数字");
        }
    }

    /** 退费同步的操作者留痕：非数字账号不阻断同步，updatedBy 留空。 */
    private Long actorIdOrNull(AuthenticatedActor actor) {
        try {
            return Long.parseLong(actor.userId());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private List<Long> parseIds(List<String> chargeIds) {
        if (chargeIds == null || chargeIds.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (String chargeId : chargeIds) {
            ids.add(parse(chargeId, "费用编号"));
        }
        return ids;
    }

    private long parse(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new DomainExceptions.ValidationException(label + "不能为空");
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            throw new DomainExceptions.ValidationException(label + "必须为数字");
        }
    }

    private String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ValidationException("请求体无法序列化");
        }
    }

    private static String text(Long id) {
        return id == null ? null : Long.toString(id);
    }

    private record BedFee(Long bedId, BigDecimal dailyFee) {
    }

    private record ChargeTouch(boolean changed, BigDecimal amount, InpatientChargeItemEntity row) {
    }

    private record SubmitPrep(
            long encounterId,
            String inpatientNo,
            String patientId,
            String payerUserId,
            String batchNo,
            String payOrderNo,
            BigDecimal total,
            int count,
            boolean zero,
            List<InpatientChargeItemEntity> lines
    ) {
        private static SubmitPrep zero(InpatientEncounterEntity encounter, String payerUserId, String batchNo, int count, BigDecimal total) {
            return new SubmitPrep(encounter.getId(), encounter.getInpatientNo(), text(encounter.getPatientId()),
                    payerUserId, batchNo, null, total, count, true, List.of());
        }

        private static SubmitPrep fresh(
                InpatientEncounterEntity encounter,
                String payerUserId,
                String batchNo,
                BigDecimal total,
                List<InpatientChargeItemEntity> lines
        ) {
            return new SubmitPrep(encounter.getId(), encounter.getInpatientNo(), text(encounter.getPatientId()),
                    payerUserId, batchNo, null, total, lines.size(), false, List.copyOf(lines));
        }

        private static SubmitPrep replay(
                InpatientEncounterEntity encounter,
                String payerUserId,
                String batchNo,
                String payOrderNo,
                BigDecimal total,
                List<InpatientChargeItemEntity> lines
        ) {
            return new SubmitPrep(encounter.getId(), encounter.getInpatientNo(), text(encounter.getPatientId()),
                    payerUserId, batchNo, payOrderNo, total, lines.size(), false, List.copyOf(lines));
        }

        private PaymentCreateRequest payment() {
            List<PaymentItem> items = new ArrayList<>();
            for (InpatientChargeItemEntity line : lines) {
                if (line.getAmount() == null || line.getAmount().signum() <= 0) {
                    continue;
                }
                BigDecimal quantity = line.getQuantity() == null ? DischargeRules.ONE_DAY : line.getQuantity();
                items.add(new PaymentItem(
                        text(line.getId()),
                        BillingPort.mapSourceTypeToPayItemType(line.getSourceType()),
                        line.getItemName(),
                        DischargeRules.money(line.getUnitPrice()),
                        quantity,
                        DischargeRules.money(line.getAmount())
                ));
            }
            return new PaymentCreateRequest(
                    BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT,
                    batchNo,
                    payerUserId,
                    patientId,
                    "住院费用结算-" + inpatientNo,
                    total,
                    items
            );
        }

        private ChargeSubmitResult result() {
            String payNo = payOrderNo == null || payOrderNo.isBlank() ? null : payOrderNo;
            return new ChargeSubmitResult(
                    text(encounterId),
                    batchNo,
                    count,
                    total,
                    DischargeRules.SUBMITTED,
                    OffsetDateTime.now(ZoneOffset.UTC),
                    payNo,
                    batchNo
            );
        }
    }
}
