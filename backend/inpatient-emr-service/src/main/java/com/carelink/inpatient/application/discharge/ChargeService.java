package com.carelink.inpatient.application.discharge;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

@Service
public class ChargeService {

    private final ChargeDomainSupport support;
    private final ChargeDailyGenerationService dailyGenerationService;
    private final ChargeSettlementSubmitService settlementSubmitService;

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
        this(assemble(new ChargeDomainSupport(
                encounterMapper, dischargeMapper, chargeMapper, wardMapper, assignmentMapper,
                bedMapper, roomMapper, roomTypeMapper, careLevelMapper, careLevelAssessmentMapper,
                taskMapper, billingPort, notificationPort, staffPort, idempotencyGuard,
                objectMapper, sqlSession, clock, insuranceSplit, transactionManager)));
    }

    private static Components assemble(ChargeDomainSupport support) {
        ChargeDailyGenerationService daily = new ChargeDailyGenerationService(support);
        return new Components(
                support,
                daily,
                new ChargeSettlementSubmitService(support, daily));
    }

    private ChargeService(Components components) {
        this(components.support, components.daily, components.settlement);
    }

    private record Components(
            ChargeDomainSupport support,
            ChargeDailyGenerationService daily,
            ChargeSettlementSubmitService settlement
    ) {
    }

    @Autowired
    public ChargeService(
            ChargeDomainSupport support,
            ChargeDailyGenerationService dailyGenerationService,
            ChargeSettlementSubmitService settlementSubmitService
    ) {
        this.support = support;
        this.dailyGenerationService = dailyGenerationService;
        this.settlementSubmitService = settlementSubmitService;
    }

    public ChargeGenerateResult generate(String encounterId, String idempotencyKey, GenerateChargeRequest request) {
        return dailyGenerationService.generate(encounterId, idempotencyKey, request);
    }

    public ChargeSubmitResult submit(String encounterId, String idempotencyKey, SubmitChargeRequest request) {
        return settlementSubmitService.submit(encounterId, idempotencyKey, request);
    }

    public PageResult<ChargeItem> list(String encounterId, String status, int page, int size) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientEncounterEntity encounter = support.requireEncounter(encounterId);
        support.assertWard(actor, encounter);
        // 服务任务已跳过/取消的费用先作废退费再展示，避免已退服务仍显示待缴。
        // 已出院患者只读查看结算明细：查询不得再同步改账。
        if (DischargeRules.inHospital(encounter.getStatus())) {
            support.transactionTemplate.executeWithoutResult(
                    tx -> dailyGenerationService.syncServiceTaskRefunds(encounter.getId(), support.actorIdOrNull(actor)));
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
        Page<InpatientChargeItemEntity> result = support.chargeMapper.selectPage(new Page<>(safePage, safeSize), query);
        List<ChargeItem> items = result.getRecords().stream()
                .map(row -> support.toItem(row, encounter.getInsuranceType())).toList();
        return PageResult.of(items, safePage, safeSize, result.getTotal());
    }

    public AccountSummary account(String encounterId) {
        AuthenticatedActor actor = ActorContext.requireStaff();
        InpatientEncounterEntity encounter = support.requireEncounter(encounterId);
        support.assertWard(actor, encounter);
        // 已出院患者只读查看账户汇总：查询不得再同步改账。
        if (DischargeRules.inHospital(encounter.getStatus())) {
            support.transactionTemplate.executeWithoutResult(
                    tx -> dailyGenerationService.syncServiceTaskRefunds(encounter.getId(), support.actorIdOrNull(actor)));
        }
        List<InpatientChargeItemEntity> rows = support.chargeMapper.selectList(new LambdaQueryWrapper<InpatientChargeItemEntity>()
                .eq(InpatientChargeItemEntity::getEncounterId, encounter.getId()));
        // 非 VOID 行汇总；存量拆分列为空的行按当前规则即时补算，不写库。
        InsuranceSplitService.Summary summary = support.insuranceSplit.summarize(rows, encounter.getInsuranceType());
        BigDecimal occurred = summary.occurredAmount();
        BigDecimal settled = summary.settledAmount();
        InpatientDischargeEntity discharge = support.findDischarge(encounter.getId());
        String settlementStatus = discharge == null || discharge.getSettlementStatus() == null
                ? DischargeRules.UNSETTLED : discharge.getSettlementStatus();
        String payOrderNo = null;
        String payStatus = null;
        String source = "LOCAL";
        if (discharge != null && discharge.getPayOrderNo() != null && !discharge.getPayOrderNo().isBlank()) {
            try {
                PayOrderStatusView remote = support.callBilling(() -> support.billingPort.queryPayOrder(discharge.getPayOrderNo()));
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
                ChargeDomainSupport.text(encounter.getId()),
                encounter.getInpatientNo(),
                occurred,
                settled,
                occurred.subtract(settled),
                settlementStatus,
                payOrderNo,
                payStatus,
                source,
                OffsetDateTime.ofInstant(support.clock.instant(), ZoneOffset.UTC),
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
        return support.idempotencyGuard.execute(actor.userId(), "charge.void", idempotencyKey, support.json(body), () ->
                support.transactionTemplate.execute(status -> voidLocked(chargeId, actor, body)));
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
        return support.idempotencyGuard.execute(actor.userId(), "charge.adjust", idempotencyKey, support.json(body), () ->
                support.transactionTemplate.execute(status -> adjustLocked(chargeId, actor, body)));
    }

    private ChargeItem voidLocked(String chargeId, AuthenticatedActor actor, VoidChargeRequest body) {
        support.sqlSession.clearCache();
        InpatientChargeItemEntity peek = support.chargeMapper.selectById(support.parse(chargeId, "费用编号"));
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("费用项不存在");
        }
        if (peek.getEncounterId() != null) {
            InpatientEncounterEntity preview = support.encounterMapper.selectById(peek.getEncounterId());
            if (preview != null && preview.getWardId() != null) {
                support.lockWard(preview.getWardId());
            }
        }
        InpatientEncounterEntity encounter = support.lockEncounter(peek.getEncounterId());
        support.assertWard(actor, encounter);
        support.requireChargeMutable(encounter, "作废");
        InpatientChargeItemEntity row = support.lockCharge(chargeId);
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
        support.insuranceSplit.applyForRow(row, encounter.getInsuranceType());
        row.setUpdatedBy(support.actorId(actor));
        support.touch(row);
        return support.toItem(row, encounter.getInsuranceType());
    }

    private ChargeItem adjustLocked(String chargeId, AuthenticatedActor actor, AdjustChargeRequest body) {
        support.sqlSession.clearCache();
        InpatientChargeItemEntity peek = support.chargeMapper.selectById(support.parse(chargeId, "费用编号"));
        if (peek == null) {
            throw new DomainExceptions.ResourceNotFoundException("费用项不存在");
        }
        if (peek.getEncounterId() != null) {
            InpatientEncounterEntity preview = support.encounterMapper.selectById(peek.getEncounterId());
            if (preview != null && preview.getWardId() != null) {
                support.lockWard(preview.getWardId());
            }
        }
        InpatientEncounterEntity encounter = support.lockEncounter(peek.getEncounterId());
        support.assertWard(actor, encounter);
        support.requireChargeMutable(encounter, "调整");
        InpatientChargeItemEntity row = support.lockCharge(chargeId);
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
        support.insuranceSplit.applyForRow(row, encounter.getInsuranceType());
        row.setUpdatedBy(support.actorId(actor));
        support.touch(row);
        return support.toItem(support.chargeMapper.selectById(row.getId()), encounter.getInsuranceType());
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
}
