package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.bed.BedModels;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeGenerateResult;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeItem;
import com.carelink.inpatient.application.discharge.DischargeModels.GenerateChargeRequest;
import com.carelink.inpatient.application.nursing.CareLevelAssessmentService;
import com.carelink.inpatient.application.nursing.NursingServiceCatalog;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.persistence.entity.BedAssignmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.BedEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelAssessmentEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.ExecutionTaskEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.RoomTypeEntity;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class ChargeDailyGenerationService {

    private final ChargeDomainSupport support;

    public ChargeDailyGenerationService(ChargeDomainSupport support) {
        this.support = support;
    }

    public ChargeGenerateResult generate(String encounterId, String idempotencyKey, GenerateChargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        GenerateChargeRequest body = request == null ? new GenerateChargeRequest(null, null, false) : request;
        DischargeRules.requireDateRange(body.fromDate(), body.toDate());
        InpatientEncounterEntity encounter = support.requireEncounter(encounterId);
        support.assertWard(actor, encounter);
        return support.idempotencyGuard.execute(actor.userId(), "charge.generate", idempotencyKey, support.json(body), () -> {
            support.requireInHospital(encounterId);
            return support.transactionTemplate.execute(status -> generateLocked(encounter.getId(), actor, body));
        });
    }

    private ChargeGenerateResult generateLocked(long encounterId, AuthenticatedActor actor, GenerateChargeRequest body) {
        support.sqlSession.clearCache();
        InpatientEncounterEntity preview = support.encounterMapper.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            support.lockWard(preview.getWardId());
        }
        InpatientEncounterEntity encounter = support.lockEncounter(encounterId);
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以生成日费");
        }
        syncServiceTaskRefunds(encounterId, support.actorIdOrNull(actor));
        boolean force = Boolean.TRUE.equals(body.forceRecalculate());
        List<BedAssignmentEntity> assignments = support.assignmentMapper.selectList(new LambdaQueryWrapper<BedAssignmentEntity>()
                .eq(BedAssignmentEntity::getEncounterId, encounterId)
                .in(BedAssignmentEntity::getStatus, "ACTIVE", "RELEASED")
                .last("FOR UPDATE"));
        // Phase 4 护理费按日分段：每一天取当日生效评估（effective_date <= day 的最新一条，
        // 同日多条以 assessed_at/id 最新为准）的级别日费，sourceId 用当日级别 id；
        // 无评估记录的日期回退 encounter.careLevelId。已提交/已结算行由 touchDaily
        // 现有逻辑保护不改，未结算行 force 重算按新级别。
        List<CareLevelAssessmentEntity> assessments = support.careLevelAssessmentMapper.selectList(
                new LambdaQueryWrapper<CareLevelAssessmentEntity>()
                        .eq(CareLevelAssessmentEntity::getEncounterId, encounterId)
                        .orderByAsc(CareLevelAssessmentEntity::getEffectiveDate)
                        .orderByAsc(CareLevelAssessmentEntity::getAssessedAt)
                        .orderByAsc(CareLevelAssessmentEntity::getId));
        // 计费即到期生效点：待生效评估到期后在此同步 encounter 当前级别；
        // 未到期评估不提前同步，其生效日前的护理费回退级别也不得取未来级别。
        CareLevelAssessmentEntity effectiveNow = CareLevelAssessmentService.latestEffectiveOnOrBefore(
                assessments, LocalDate.now(support.clock.withZone(DischargeRules.BUSINESS_ZONE)));
        if (effectiveNow != null && effectiveNow.getCareLevelId() != null
                && !effectiveNow.getCareLevelId().equals(encounter.getCareLevelId())) {
            encounter.setCareLevelId(effectiveNow.getCareLevelId());
            encounter.setUpdatedBy(support.actorIdOrNull(actor));
            if (support.encounterMapper.updateById(encounter) != 1) {
                throw DomainExceptions.ConcurrencyConflictException.versionConflict("住院记录版本已变化");
            }
        }
        Map<Long, BigDecimal> careFeeByLevel = new java.util.HashMap<>();
        int generated = 0;
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        List<ChargeItem> items = new ArrayList<>();
        LocalDateTime now = support.now();
        long actorId = support.actorId(actor);
        for (LocalDate day = body.fromDate(); !day.isAfter(body.toDate()); day = day.plusDays(1)) {
            BedFee bedFee = bedFeeForDay(assignments, day);
            if (bedFee != null) {
                ChargeTouch touch = touchDaily(encounter, actorId, now, day, force,
                        DischargeRules.bedChargeKey(encounterId, day), DischargeRules.BED_DAILY, bedFee.bedId(),
                        "BED", "床位费", bedFee.dailyFee());
                if (touch.changed()) {
                    generated++;
                    total = total.add(touch.amount());
                    items.add(support.toItem(touch.row(), encounter.getInsuranceType()));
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
                    items.add(support.toItem(touch.row(), encounter.getInsuranceType()));
                }
            }
        }
        return new ChargeGenerateResult(
                ChargeDomainSupport.text(encounterId),
                generated,
                total,
                items,
                OffsetDateTime.ofInstant(support.clock.instant(), ZoneOffset.UTC)
        );
    }

    void syncServiceTaskRefunds(long encounterId, Long actorId) {
        List<InpatientChargeItemEntity> charges = support.chargeMapper.selectList(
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
        List<ExecutionTaskEntity> tasks = support.taskMapper.selectList(new LambdaQueryWrapper<ExecutionTaskEntity>()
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
                support.touch(charge);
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
        InpatientChargeItemEntity existing = support.chargeMapper.selectByChargeKeyForUpdate(chargeKey);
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
            support.insuranceSplit.apply(row, encounter.getInsuranceType(),
                    ChargeCatalog.classify(sourceType, itemCode, null));
            row.setCreatedBy(actorId);
            row.setUpdatedBy(actorId);
            support.chargeMapper.insert(row);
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
        support.insuranceSplit.apply(existing, encounter.getInsuranceType(),
                ChargeCatalog.classify(sourceType, itemCode, null));
        existing.setUpdatedBy(actorId);
        // version 乐观锁：updateById 带 @Version 条件，冲突抛版本冲突。
        support.touch(existing);
        return new ChargeTouch(true, price, existing);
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
        BedEntity bed = support.bedMapper.selectById(chosen.getBedId());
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
        RoomEntity room = support.roomMapper.selectById(bed.getRoomId());
        if (room == null || room.getRoomTypeId() == null) {
            return null;
        }
        RoomTypeEntity roomType = support.roomTypeMapper.selectById(room.getRoomTypeId());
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
        CareLevelEntity level = support.careLevelMapper.selectById(careLevelId);
        return level == null ? null : level.getDailyFee();
    }

    private record BedFee(Long bedId, BigDecimal dailyFee) {
    }

    private record ChargeTouch(boolean changed, BigDecimal amount, InpatientChargeItemEntity row) {
    }
}
