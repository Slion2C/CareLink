package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.carelink.inpatient.application.common.PersistenceFailures;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.BillingPort.PayOrderView;
import com.carelink.inpatient.application.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * 结算批次的缴费单回填、确定性失败回退与 SETTLING 卡死恢复扫描。
 * 从 ChargeSettlementSubmitService 抽出，提交编排只负责受理与建单调用；
 * 回填/回退均在病区锁+行锁内校验批次仍为当前批次，避免覆盖并发成功结算。
 */
final class ChargeSettlementBatchSupport {

    private final ChargeDomainSupport support;

    ChargeSettlementBatchSupport(ChargeDomainSupport support) {
        this.support = support;
    }

    /**
     * 结算 SETTLING 卡死恢复扫描：批次已提交但缴费单号未回填且超过时限
     * （建单请求中断/进程重启/回填失败），以原批次号为幂等键向缴费端重放建单
     * 并回填单号——缴费端已建单则返回原单，不重复建单；
     * 确定性校验拒绝则回退批次到未提交可修正重提；
     * 外部服务不可用（结果不确定）保留批次等下轮扫描，绝不换批次重建。
     *
     * @return 本次恢复完成（回填缴费单或回退批次）的批次数
     */
    int recoverStale(java.time.Duration staleAfter, int limit) {
        LocalDateTime cutoff = support.now().minus(staleAfter);
        List<InpatientDischargeEntity> stale = support.dischargeMapper.selectList(
                new LambdaQueryWrapper<InpatientDischargeEntity>()
                        .eq(InpatientDischargeEntity::getSettlementStatus, DischargeRules.SETTLING)
                        .eq(InpatientDischargeEntity::getStatus, DischargeRules.SETTLEMENT_PENDING)
                        .and(wrapper -> wrapper
                                .isNull(InpatientDischargeEntity::getPayOrderNo)
                                .or()
                                .eq(InpatientDischargeEntity::getPayOrderNo, ""))
                        .le(InpatientDischargeEntity::getUpdatedAt, cutoff)
                        .orderByAsc(InpatientDischargeEntity::getUpdatedAt)
                        .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
        AuthenticatedActor system = new AuthenticatedActor(
                "0", "system", Set.of(RoleCode.ADMIN), Set.of(), null, "SYSTEM");
        int recovered = 0;
        for (InpatientDischargeEntity discharge : stale) {
            if (recoverOneSettling(discharge, system)) {
                recovered++;
            }
        }
        return recovered;
    }

    private boolean recoverOneSettling(InpatientDischargeEntity discharge, AuthenticatedActor system) {
        String batchNo = discharge.getSettlementNo();
        Long encounterId = discharge.getEncounterId();
        if (batchNo == null || batchNo.isBlank() || encounterId == null
                || discharge.getPayerUserId() == null) {
            return false;
        }
        InpatientEncounterEntity encounter = support.encounterRepository.selectById(encounterId);
        if (encounter == null) {
            return false;
        }
        List<InpatientChargeItemEntity> batch = support.chargeMapper.selectList(
                new LambdaQueryWrapper<InpatientChargeItemEntity>()
                        .eq(InpatientChargeItemEntity::getEncounterId, encounterId)
                        .eq(InpatientChargeItemEntity::getSettlementNo, batchNo)
                        .eq(InpatientChargeItemEntity::getStatus, DischargeRules.SUBMITTED));
        if (batch.isEmpty()) {
            return false;
        }
        BigDecimal total = discharge.getSettlementAmount() == null
                ? DischargeRules.sum(batch) : DischargeRules.money(discharge.getSettlementAmount());
        ChargeSettlementSubmitService.SubmitPrep prep =
                ChargeSettlementSubmitService.SubmitPrep.replay(encounter, Long.toString(discharge.getPayerUserId()),
                batchNo, null, total, batch);
        PayOrderView pay;
        try {
            pay = support.callBilling(() -> support.billingPort.createPayOrder(
                    prep.payment(), IdempotencyKeys.fit(batchNo)));
        } catch (DomainExceptions.ValidationException ex) {
            // 缴费端确定性拒绝（单确定未建成）：回退批次，费用可修正后重提。
            rollbackSubmittedBatch(encounterId, batchNo, system);
            return true;
        } catch (RuntimeException ex) {
            // 结果不确定：保留原批次，下轮扫描以同批次号幂等重放。
            return false;
        }
        if (pay == null || pay.payOrderNo() == null || pay.payOrderNo().isBlank()) {
            return false;
        }
        try {
            PersistenceFailures.run(
                    () -> support.transactionTemplate.executeWithoutResult(
                            status -> backfillPayOrder(encounterId, batchNo, pay.payOrderNo(), system)),
                    "缴费单号已被其他结算记录占用，结算未完成，请刷新后重试");
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    void backfillPayOrder(long encounterId, String batchNo, String payOrderNo, AuthenticatedActor actor) {
        support.sqlSession.clearCache();
        InpatientEncounterEntity preview = support.encounterRepository.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            support.lockWard(preview.getWardId());
        }
        support.lockEncounter(encounterId);
        InpatientDischargeEntity discharge = support.lockDischarge(encounterId);
        if (discharge == null || !batchNo.equals(discharge.getSettlementNo())
                || !DischargeRules.SETTLEMENT_PENDING.equals(discharge.getStatus())
                || !DischargeRules.SETTLING.equals(discharge.getSettlementStatus())
                || DischargeRules.CANCELLED.equals(discharge.getStatus())
                || DischargeRules.COMPLETED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("结算批次已变化，不能回写缴费单");
        }
        List<InpatientChargeItemEntity> rows = support.chargeMapper.selectByEncounterForUpdate(encounterId);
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
        long actorId = support.actorId(actor);
        if (discharge.getPayOrderNo() == null || discharge.getPayOrderNo().isBlank()) {
            discharge.setPayOrderNo(payOrderNo);
            discharge.setUpdatedBy(actorId);
            support.touch(discharge);
        }
        for (InpatientChargeItemEntity row : rows) {
            if (batchNo.equals(row.getSettlementNo()) && (row.getPayOrderNo() == null || row.getPayOrderNo().isBlank())) {
                row.setPayOrderNo(payOrderNo);
                row.setUpdatedBy(actorId);
                support.touch(row);
            }
        }
    }

    /**
     * 结算建单确定性失败的恢复路径：批次费用回退未提交、出院流程回退未结算，
     * 费用可作废/修正后重新提交，不再因已提交不可作废而死锁出院。
     * 仅当批次仍为当前批次、尚未回写缴费单时执行；状态已变化则不回退，
     * 避免覆盖并发的成功结算。回退本身失败不掩盖原始建单失败原因。
     */
    void rollbackSubmittedBatch(long encounterId, String batchNo, AuthenticatedActor actor) {
        try {
            support.transactionTemplate.executeWithoutResult(status -> {
                support.sqlSession.clearCache();
                InpatientEncounterEntity preview = support.encounterRepository.selectById(encounterId);
                if (preview != null && preview.getWardId() != null) {
                    support.lockWard(preview.getWardId());
                }
                support.lockEncounter(encounterId);
                InpatientDischargeEntity discharge = support.lockDischarge(encounterId);
                if (discharge == null || !batchNo.equals(discharge.getSettlementNo())
                        || !DischargeRules.SETTLEMENT_PENDING.equals(discharge.getStatus())
                        || !DischargeRules.SETTLING.equals(discharge.getSettlementStatus())
                        || (discharge.getPayOrderNo() != null && !discharge.getPayOrderNo().isBlank())) {
                    return;
                }
                long actorId = support.actorId(actor);
                for (InpatientChargeItemEntity row : support.chargeMapper.selectByEncounterForUpdate(encounterId)) {
                    if (!batchNo.equals(row.getSettlementNo())
                            || !DischargeRules.SUBMITTED.equals(row.getStatus())) {
                        continue;
                    }
                    row.setStatus(DischargeRules.UNBILLED);
                    row.setSettlementNo(null);
                    row.setPayOrderNo(null);
                    row.setSubmittedAt(null);
                    row.setUpdatedBy(actorId);
                    support.touch(row);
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
                support.touch(discharge);
            });
        } catch (RuntimeException ignored) {
            // 回退失败时保留原批次，原始校验失败仍向上抛出供定位。
        }
    }

}
