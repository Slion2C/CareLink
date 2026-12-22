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
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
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
    private final BillingPort billingPort;
    private final NotificationPort notificationPort;
    private final StaffPort staffPort;
    private final IdempotencyGuard idempotencyGuard;
    private final ObjectMapper objectMapper;
    private final SqlSession sqlSession;
    private final Clock clock;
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
            BillingPort billingPort,
            NotificationPort notificationPort,
            StaffPort staffPort,
            IdempotencyGuard idempotencyGuard,
            ObjectMapper objectMapper,
            SqlSession sqlSession,
            Clock clock,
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
        this.billingPort = billingPort;
        this.notificationPort = notificationPort;
        this.staffPort = staffPort;
        this.idempotencyGuard = idempotencyGuard;
        this.objectMapper = objectMapper;
        this.sqlSession = sqlSession;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public PageResult<ChargeItem> list(String encounterId, String status, int page, int size) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientEncounterEntity encounter = requireEncounter(encounterId);
        assertWard(actor, encounter);
        int safePage = Math.max(page, 1);
        int safeSize = size < 1 ? 50 : Math.min(size, 200);
        LambdaQueryWrapper<InpatientChargeItemEntity> query = new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getEncounterId, encounter.getId())
                .orderByAsc(InpatientChargeItemEntity::getChargeDate)
                .orderByAsc(InpatientChargeItemEntity::getId);
        if (status != null && !status.isBlank()) {
            query.eq(InpatientChargeItemEntity::getStatus, status.trim());
        }
        Page<InpatientChargeItemEntity> result = chargeMapper.selectPage(new Page<>(safePage, safeSize), query);
        List<ChargeItem> items = result.getRecords().stream().map(this::toItem).toList();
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
        List<InpatientChargeItemEntity> rows = chargeMapper.selectList(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getEncounterId, encounter.getId()));
        BigDecimal occurred = BigDecimal.ZERO.setScale(2);
        BigDecimal settled = BigDecimal.ZERO.setScale(2);
        for (InpatientChargeItemEntity row : rows) {
            if (row.getAmount() == null || DischargeRules.VOID.equals(row.getStatus())) {
                continue;
            }
            BigDecimal amount = DischargeRules.money(row.getAmount());
            occurred = occurred.add(amount);
            if (DischargeRules.SETTLED.equals(row.getStatus())) {
                settled = settled.add(amount);
            }
        }
        InpatientDischargeEntity discharge = findDischarge(encounter.getId());
        String settlementStatus = discharge == null || discharge.getSettlementStatus() == null
                ? DischargeRules.UNSETTLED : discharge.getSettlementStatus();
        String payOrderNo = null;
        String payStatus = null;
        String source = "LOCAL";
        if (discharge != null && discharge.getPayOrderNo() != null && !discharge.getPayOrderNo().isBlank()) {
            PayOrderStatusView remote = callBilling(() -> billingPort.queryPayOrder(discharge.getPayOrderNo()));
            if (remote == null) {
                throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用");
            }
            payOrderNo = remote.payOrderNo();
            payStatus = remote.status();
            source = "LOCAL_WITH_PAYMENT";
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
                null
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
        DischargeRules.requireAdjustable(body.quantity(), body.unitPrice(), body.amount());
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
        if (!DischargeRules.IN_HOSPITAL.equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以生成日费");
        }
        boolean force = Boolean.TRUE.equals(body.forceRecalculate());
        List<BedAssignmentEntity> assignments = assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, "ACTIVE", "RELEASED")
                .last("FOR UPDATE"));
        BigDecimal careFee = lookupCareFee(encounter.getCareLevelId());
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
                    items.add(toItem(touch.row()));
                }
            }
            if (careFee != null) {
                ChargeTouch touch = touchDaily(encounter, actorId, now, day, force,
                        DischargeRules.careChargeKey(encounterId, day), DischargeRules.CARE_DAILY, encounter.getCareLevelId(),
                        "CARE", "护理费", careFee);
                if (touch.changed()) {
                    generated++;
                    total = total.add(touch.amount());
                    items.add(toItem(touch.row()));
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
            row.setSelfPayFlag(0);
            row.setReimbursableFlag(1);
            row.setCreatedBy(actorId);
            row.setUpdatedBy(actorId);
            chargeMapper.insert(row);
            return new ChargeTouch(true, price, row);
        }
        if (!DischargeRules.UNBILLED.equals(existing.getStatus()) || !force) {
            return new ChargeTouch(false, BigDecimal.ZERO.setScale(2), existing);
        }
        existing.setUnitPrice(price);
        existing.setAmount(price);
        existing.setQuantity(DischargeRules.ONE_DAY);
        existing.setUpdatedBy(actorId);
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
        PayOrderView pay = callBilling(() -> billingPort.createPayOrder(prep.payment(), IdempotencyKeys.fit(prep.batchNo())));
        if (pay == null || pay.payOrderNo() == null || pay.payOrderNo().isBlank()) {
            throw new DomainExceptions.ExternalServiceException("公共缴费服务不可用");
        }
        transactionTemplate.executeWithoutResult(status -> backfillPayOrder(prep.encounterId(), prep.batchNo(), pay.payOrderNo(), actor));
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
        if (!DischargeRules.IN_HOSPITAL.equals(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以提交结算");
        }
        InpatientDischargeEntity discharge = lockDischarge(encounterId);
        if (discharge == null || DischargeRules.COMPLETED.equals(discharge.getStatus()) || DischargeRules.CANCELLED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("提交结算前必须先发起且未完成的出院流程");
        }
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
        row.setUpdatedBy(actorId(actor));
        touch(row);
        return toItem(row);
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
        row.setQuantity(body.quantity());
        row.setUnitPrice(body.unitPrice());
        row.setAmount(DischargeRules.money(body.amount()));
        row.setUpdatedBy(actorId(actor));
        touch(row);
        return toItem(chargeMapper.selectById(row.getId()));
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
        if (bed == null || bed.getRoomId() == null) {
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
        if (!DischargeRules.IN_HOSPITAL.equals(encounter.getStatus())) {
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

    private ChargeItem toItem(InpatientChargeItemEntity row) {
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
                row.getSelfPayFlag() != null && row.getSelfPayFlag() != 0,
                row.getReimbursableFlag() == null || row.getReimbursableFlag() != 0,
                row.getVersion()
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
