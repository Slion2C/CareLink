package com.carelink.inpatient.application.discharge;

import com.carelink.inpatient.application.config.PersistenceFailures;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeSubmitResult;
import com.carelink.inpatient.application.discharge.DischargeModels.SubmitChargeRequest;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PayOrderView;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PaymentCreateRequest;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PaymentItem;
import com.carelink.inpatient.infrastructure.integration.port.IdempotencyKeys;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class ChargeSettlementSubmitService {

    private final ChargeDomainSupport support;
    private final ChargeDailyGenerationService dailyGenerationService;

    public ChargeSettlementSubmitService(
            ChargeDomainSupport support,
            ChargeDailyGenerationService dailyGenerationService
    ) {
        this.support = support;
        this.dailyGenerationService = dailyGenerationService;
    }

    public ChargeSubmitResult submit(String encounterId, String idempotencyKey, SubmitChargeRequest request) {
        AuthenticatedActor actor = ActorContext.requireRole(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.HEAD_NURSE);
        SubmitChargeRequest body = request == null ? new SubmitChargeRequest(List.of(), null) : request;
        long payerId = DischargeRules.requirePayerUserId(body.payerUserId(), actor);
        String payerUserId = Long.toString(payerId);
        InpatientEncounterEntity encounter = support.requireEncounter(encounterId);
        support.assertWard(actor, encounter);
        return support.idempotencyGuard.execute(actor.userId(), "charge.submit", idempotencyKey, support.json(body), () -> {
            support.requireInHospital(encounterId);
            assertNotStaffPayer(payerUserId);
            return submitOutsideTransaction(encounter.getId(), actor, payerId, payerUserId, support.parseIds(body.chargeIds()));
        });
    }

    private ChargeSubmitResult submitOutsideTransaction(
            long encounterId,
            AuthenticatedActor actor,
            long payerId,
            String payerUserId,
            List<Long> requestedIds
    ) {
        SubmitPrep prep = support.transactionTemplate.execute(status -> prepareSubmit(encounterId, actor, payerId, payerUserId, requestedIds));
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
            pay = support.callBilling(() -> support.billingPort.createPayOrder(prep.payment(), IdempotencyKeys.fit(prep.batchNo())));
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
                () -> support.transactionTemplate.executeWithoutResult(
                        status -> backfillPayOrder(prep.encounterId(), prep.batchNo(), pay.payOrderNo(), actor)),
                "缴费单号已被其他结算记录占用，结算未完成，请刷新后重试");
        notifySettlement(payerUserId, prep);
        return new ChargeSubmitResult(
                ChargeDomainSupport.text(prep.encounterId()),
                prep.batchNo(),
                prep.count(),
                prep.total(),
                DischargeRules.SUBMITTED,
                OffsetDateTime.ofInstant(support.clock.instant(), ZoneOffset.UTC),
                pay.payOrderNo(),
                prep.batchNo()
        );
    }

    private SubmitPrep prepareSubmit(long encounterId, AuthenticatedActor actor, long payerId, String payerUserId, List<Long> requestedIds) {
        support.sqlSession.clearCache();
        InpatientEncounterEntity preview = support.encounterMapper.selectById(encounterId);
        if (preview != null && preview.getWardId() != null) {
            support.lockWard(preview.getWardId());
        }
        InpatientEncounterEntity encounter = support.lockEncounter(encounterId);
        if (!DischargeRules.inHospital(encounter.getStatus())) {
            throw new DomainExceptions.StateConflictException("只有在院患者可以提交结算");
        }
        InpatientDischargeEntity discharge = support.lockDischarge(encounterId);
        if (discharge == null || DischargeRules.COMPLETED.equals(discharge.getStatus()) || DischargeRules.CANCELLED.equals(discharge.getStatus())) {
            throw new DomainExceptions.StateConflictException("提交结算前必须先发起且未完成的出院流程");
        }
        // 提交结算前最后同步：已跳过/取消的服务费用作废，不进结算批次。
        dailyGenerationService.syncServiceTaskRefunds(encounterId, support.actorIdOrNull(actor));
        List<InpatientChargeItemEntity> rows = support.chargeMapper.selectByEncounterForUpdate(encounterId);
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
        String batchNo = support.nextBatchNo();
        LocalDateTime now = support.now();
        long actorId = support.actorId(actor);
        if (total.signum() == 0) {
            for (InpatientChargeItemEntity row : unbilled) {
                row.setStatus(DischargeRules.SETTLED);
                row.setSettlementNo(batchNo);
                row.setSettledAt(now);
                row.setUpdatedBy(actorId);
                support.touch(row);
            }
            discharge.setSettlementNo(batchNo);
            discharge.setPayerUserId(payerId);
            discharge.setSettlementAmount(BigDecimal.ZERO.setScale(2));
            discharge.setSettlementStatus(DischargeRules.SETTLED);
            discharge.setPayOrderNo(null);
            discharge.setSettledAt(now);
            discharge.setStatus(DischargeRules.SETTLEMENT_PENDING);
            discharge.setUpdatedBy(actorId);
            support.touch(discharge);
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
            support.touch(row);
        }
        discharge.setSettlementNo(batchNo);
        discharge.setPayerUserId(payerId);
        discharge.setSettlementAmount(total);
        discharge.setSettlementStatus(DischargeRules.SETTLING);
        discharge.setStatus(DischargeRules.SETTLEMENT_PENDING);
        discharge.setUpdatedBy(actorId);
        support.touch(discharge);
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
        support.sqlSession.clearCache();
        InpatientEncounterEntity preview = support.encounterMapper.selectById(encounterId);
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
    private void rollbackSubmittedBatch(long encounterId, String batchNo, AuthenticatedActor actor) {
        try {
            support.transactionTemplate.executeWithoutResult(status -> {
                support.sqlSession.clearCache();
                InpatientEncounterEntity preview = support.encounterMapper.selectById(encounterId);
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

    private void notifySettlement(String payerUserId, SubmitPrep prep) {
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("inpatientNo", prep.inpatientNo());
            params.put("batchNo", prep.batchNo());
            params.put("amount", prep.total().toPlainString());
            support.notificationPort.sendBatch(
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
            support.staffPort.getDoctorByUser(payerUserId);
            throw new DomainExceptions.AccessDeniedForResourceException("不能使用医护登录账号代付住院费用");
        } catch (DomainExceptions.ResourceNotFoundException ignored) {
            // 没有医生档案才继续检查护士。
        }
        try {
            support.staffPort.getNurseByUser(payerUserId);
            throw new DomainExceptions.AccessDeniedForResourceException("不能使用医护登录账号代付住院费用");
        } catch (DomainExceptions.ResourceNotFoundException ignored) {
            // 患者或授权代办账号不在医护目录中。
        }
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
            return new SubmitPrep(encounter.getId(), encounter.getInpatientNo(), ChargeDomainSupport.text(encounter.getPatientId()),
                    payerUserId, batchNo, null, total, count, true, List.of());
        }

        private static SubmitPrep fresh(
                InpatientEncounterEntity encounter,
                String payerUserId,
                String batchNo,
                BigDecimal total,
                List<InpatientChargeItemEntity> lines
        ) {
            return new SubmitPrep(encounter.getId(), encounter.getInpatientNo(), ChargeDomainSupport.text(encounter.getPatientId()),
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
            return new SubmitPrep(encounter.getId(), encounter.getInpatientNo(), ChargeDomainSupport.text(encounter.getPatientId()),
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
                        ChargeDomainSupport.text(line.getId()),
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
                    ChargeDomainSupport.text(encounterId),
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
