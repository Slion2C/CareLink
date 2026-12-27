package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.discharge.DischargeModels.AdjustChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.CancelDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.CompleteDischargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.VoidChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeService;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.application.port.BillingPort;
import com.carelink.inpatient.application.port.NotificationPort;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.WardEntity;
import com.carelink.inpatient.infrastructure.persistence.mapper.BedAssignmentMapper;
import com.carelink.inpatient.application.port.BedRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelAssessmentMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.CareLevelMapper;
import com.carelink.inpatient.application.port.EmrRecordRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.ExecutionTaskMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientChargeItemMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientDischargeMapper;
import com.carelink.inpatient.application.port.InpatientEncounterRepository;
import com.carelink.inpatient.infrastructure.persistence.mapper.InpatientOrderMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomMapper;
import com.carelink.inpatient.infrastructure.persistence.mapper.RoomTypeMapper;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 低项 2/4：出院门禁缺项提示须与实际一致（未结算/未缴费/小结未签字分别提示）；
 * 已出院患者结算只读，费用调整/作废必须被服务端拒绝。
 */
class DischargeGateAndReadonlyTest {

    private InpatientEncounterRepository encounterRepository;
    private InpatientDischargeMapper dischargeMapper;
    private InpatientChargeItemMapper chargeMapper;
    private InpatientOrderMapper orderMapper;
    private EmrRecordRepository emrRecordRepository;
    private WardRepository wardRepository;
    private BillingPort billingPort;
    private DischargeService dischargeService;

    private InpatientEncounterEntity encounter;
    private InpatientDischargeEntity discharge;

    @BeforeEach
    void setUp() {
        encounterRepository = mock(InpatientEncounterRepository.class);
        dischargeMapper = mock(InpatientDischargeMapper.class);
        chargeMapper = mock(InpatientChargeItemMapper.class);
        orderMapper = mock(InpatientOrderMapper.class);
        emrRecordRepository = mock(EmrRecordRepository.class);
        wardRepository = mock(WardRepository.class);
        billingPort = mock(BillingPort.class);

        IdempotencyGuard guard = mock(IdempotencyGuard.class);
        when(guard.execute(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));

        dischargeService = new DischargeService(
                encounterRepository, dischargeMapper, chargeMapper, orderMapper, emrRecordRepository,
                wardRepository, mock(BedRepository.class), mock(BedAssignmentMapper.class), billingPort,
                InsuranceSplitService.withDefaults(), guard, new ObjectMapper().findAndRegisterModules(), mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC), txManager);

        encounter = new InpatientEncounterEntity();
        encounter.setId(1L);
        encounter.setPatientId(10001L);
        encounter.setWardId(1L);
        encounter.setStatus("IN_HOSPITAL");
        encounter.setVersion(0);

        discharge = new InpatientDischargeEntity();
        discharge.setId(9L);
        discharge.setEncounterId(1L);
        discharge.setStatus("PLANNED");
        discharge.setSettlementStatus("UNSETTLED");
        discharge.setVersion(0);

        WardEntity ward = new WardEntity();
        ward.setId(1L);
        ward.setWardCode("W01");
        when(wardRepository.selectById(1L)).thenReturn(ward);
        when(encounterRepository.selectById(1L)).thenReturn(encounter);
        when(dischargeMapper.selectById(9L)).thenReturn(discharge);
        when(chargeMapper.selectList(any())).thenReturn(List.of());
        when(emrRecordRepository.selectList(any())).thenReturn(List.of(summary("SIGNED")));
        when(orderMapper.selectCount(any())).thenReturn(0L);

        AuthenticatedActor actor = new AuthenticatedActor(
                "2001", "resident", Set.of(RoleCode.RESIDENT), Set.of("W01"), null, "test", Set.of());
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private EmrRecordEntity summary(String status) {
        EmrRecordEntity row = new EmrRecordEntity();
        row.setId(7L);
        row.setEncounterId(1L);
        row.setRecordType("DISCHARGE");
        row.setStatus(status);
        return row;
    }

    private InpatientChargeItemEntity charge(String status, String settlementNo) {
        InpatientChargeItemEntity row = new InpatientChargeItemEntity();
        row.setId(6L);
        row.setEncounterId(1L);
        row.setStatus(status);
        row.setSettlementNo(settlementNo);
        row.setAmount(new BigDecimal("120.00"));
        row.setVersion(0);
        return row;
    }

    private void complete() {
        dischargeService.complete("9", "idem-gate", new CompleteDischargeRequest(null, null));
    }

    @Test
    void unsettledChargesAreReportedAsUnsettledNotUnpaidOrZeroFee() {
        when(chargeMapper.selectList(any())).thenReturn(List.of(charge("UNBILLED", null)));

        assertThatThrownBy(this::complete)
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("未结算")
                .hasMessageNotContaining("未缴费")
                .hasMessageNotContaining("零费用");
        verify(billingPort, never()).queryPayOrder(anyString());
    }

    @Test
    void submittedButUnpaidIsReportedAsUnpaidNotUnsettled() {
        discharge.setStatus("SETTLEMENT_PENDING");
        discharge.setSettlementNo("SET-1");
        discharge.setPayOrderNo("PAY-1");
        discharge.setSettlementAmount(new BigDecimal("120.00"));
        discharge.setSettlementStatus("SETTLING");
        when(chargeMapper.selectList(any())).thenReturn(List.of(charge("SUBMITTED", "SET-1")));
        when(billingPort.queryPayOrder("PAY-1")).thenReturn(new BillingPort.PayOrderStatusView(
                "PAY-1", BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "SET-1", "10001",
                new BigDecimal("120.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                "PENDING_PAYMENT", null, null, null));

        assertThatThrownBy(this::complete)
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("已结算")
                .hasMessageContaining("未缴费")
                .hasMessageNotContaining("未结算");
    }

    @Test
    void unsignedSummaryAndUnsettledAreBothListedAccurately() {
        when(emrRecordRepository.selectList(any())).thenReturn(List.of(summary("DRAFT")));
        when(chargeMapper.selectList(any())).thenReturn(List.of(charge("UNBILLED", null)));

        assertThatThrownBy(this::complete)
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("出院小结未签字")
                .hasMessageContaining("未结算");
    }

    @Test
    void missingSummaryIsNotReportedAsUnsignedDraft() {
        when(emrRecordRepository.selectList(any())).thenReturn(List.of());
        discharge.setStatus("SETTLEMENT_PENDING");
        discharge.setSettlementNo("SET-0");
        discharge.setSettlementAmount(BigDecimal.ZERO.setScale(2));
        discharge.setSettlementStatus("SETTLED");

        assertThatThrownBy(this::complete)
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("尚未创建出院小结")
                .hasMessageNotContaining("未签字（");
    }

    @Test
    void refundCancelVoidsChargesAndClearsSplitColumns() {
        discharge.setStatus("SETTLEMENT_PENDING");
        discharge.setSettlementNo("SET-1");
        discharge.setPayOrderNo("PAY-1");
        discharge.setSettlementAmount(new BigDecimal("120.00"));
        discharge.setSettlementStatus("SETTLED");
        InpatientChargeItemEntity row = charge("SUBMITTED", "SET-1");
        row.setCategory("DRUG");
        row.setSelfPayAmount(new BigDecimal("24.00"));
        row.setReimbursableAmount(new BigDecimal("96.00"));
        row.setSplitStatus("CONFIRMED");
        row.setSplitRuleSource("EMPLOYEE_MI:0.8");
        row.setSelfPayFlag(0);
        row.setReimbursableFlag(1);
        when(encounterRepository.selectOne(any())).thenReturn(encounter);
        when(dischargeMapper.selectOne(any())).thenReturn(discharge);
        when(chargeMapper.selectByEncounterForUpdate(1L)).thenReturn(List.of(row));
        when(chargeMapper.updateById(any(InpatientChargeItemEntity.class))).thenReturn(1);
        when(dischargeMapper.updateById(any(InpatientDischargeEntity.class))).thenReturn(1);
        when(billingPort.queryPayOrder("PAY-1")).thenReturn(new BillingPort.PayOrderStatusView(
                "PAY-1", BillingPort.BIZ_TYPE_INPATIENT_SETTLEMENT, "SET-1", "10001",
                new BigDecimal("120.00"), new BigDecimal("120.00"), BigDecimal.ZERO,
                "PAID", null, null, null));
        when(billingPort.refundPayOrder(any(), anyString())).thenReturn(new BillingPort.RefundView(
                "RF-1", "PAY-1", new BigDecimal("120.00"), null, "SUCCESS"));

        dischargeService.cancel("9", "idem-refund", new CancelDischargeRequest("患者暂缓出院", 0));

        assertThat(row.getStatus()).isEqualTo("VOID");
        assertThat(row.getSelfPayAmount()).isEqualByComparingTo("0.00");
        assertThat(row.getReimbursableAmount()).isEqualByComparingTo("0.00");
        assertThat(row.getSplitStatus()).isEqualTo("VOID");
        assertThat(row.getSplitRuleSource()).isEqualTo("VOID");
        assertThat(row.getSelfPayFlag()).isZero();
        assertThat(row.getReimbursableFlag()).isZero();
        // markRefundPending + finalizeRefundLocked 各落库一次费用行，清零随第二次写入
        verify(chargeMapper, org.mockito.Mockito.times(2))
                .updateById(any(InpatientChargeItemEntity.class));
    }

    @Test
    void dischargedAccountStaysReadableWhenPayOrderNoLongerQueryable() {
        encounter.setStatus("DISCHARGED");
        encounter.setInsuranceType("RESIDENT_MI");
        discharge.setStatus("COMPLETED");
        discharge.setSettlementStatus("SETTLED");
        discharge.setPayOrderNo("PAY-1");
        InpatientChargeItemEntity row = charge("SETTLED", "SET-1");
        row.setCategory("BED");
        row.setSelfPayAmount(new BigDecimal("48.00"));
        row.setReimbursableAmount(new BigDecimal("72.00"));
        row.setSplitStatus("CONFIRMED");
        when(chargeMapper.selectList(any())).thenReturn(List.of(row));
        when(dischargeMapper.selectOne(any())).thenReturn(discharge);
        when(billingPort.queryPayOrder("PAY-1"))
                .thenThrow(new DomainExceptions.ResourceNotFoundException("支付单不存在: PAY-1"));

        IdempotencyGuard guard = mock(IdempotencyGuard.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        ChargeService chargeService = new ChargeService(
                encounterRepository, dischargeMapper, chargeMapper, wardRepository,
                mock(BedAssignmentMapper.class), mock(BedRepository.class), mock(RoomMapper.class),
                mock(RoomTypeMapper.class), mock(CareLevelMapper.class),
                mock(CareLevelAssessmentMapper.class), mock(ExecutionTaskMapper.class),
                billingPort, mock(NotificationPort.class), mock(StaffPort.class), guard,
                new ObjectMapper().findAndRegisterModules(), mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC),
                InsuranceSplitService.withDefaults(), txManager);

        var account = chargeService.account("1");
        assertThat(account.occurredAmount()).isEqualByComparingTo("120.00");
        assertThat(account.settledAmount()).isEqualByComparingTo("120.00");
        assertThat(account.payOrderNo()).isEqualTo("PAY-1");
        assertThat(account.payStatus()).isNull();
    }

    @Test
    void dischargedPatientChargesCannotBeAdjustedOrVoided() {
        encounter.setStatus("DISCHARGED");
        InpatientChargeItemEntity row = charge("UNBILLED", null);
        when(chargeMapper.selectById(6L)).thenReturn(row);
        when(encounterRepository.selectOne(any())).thenReturn(encounter);
        when(chargeMapper.selectByIdForUpdate(6L)).thenReturn(row);

        IdempotencyGuard guard = mock(IdempotencyGuard.class);
        when(guard.execute(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        ChargeService chargeService = new ChargeService(
                encounterRepository, dischargeMapper, chargeMapper, wardRepository,
                mock(BedAssignmentMapper.class), mock(BedRepository.class), mock(RoomMapper.class),
                mock(RoomTypeMapper.class), mock(CareLevelMapper.class),
                mock(CareLevelAssessmentMapper.class), mock(ExecutionTaskMapper.class),
                billingPort, mock(NotificationPort.class), mock(StaffPort.class), guard,
                new ObjectMapper().findAndRegisterModules(), mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC),
                InsuranceSplitService.withDefaults(), txManager);

        assertThatThrownBy(() -> chargeService.adjust("6", "idem-adj",
                new AdjustChargeRequest(new BigDecimal("1"), new BigDecimal("100.00"),
                        new BigDecimal("100.00"), "调整", 0)))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("已出院")
                .hasMessageContaining("只读");
        assertThatThrownBy(() -> chargeService.voidCharge("6", "idem-void",
                new VoidChargeRequest("作废", 0)))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("已出院")
                .hasMessageContaining("只读");
        verify(chargeMapper, never()).updateById(any(InpatientChargeItemEntity.class));
    }
}
