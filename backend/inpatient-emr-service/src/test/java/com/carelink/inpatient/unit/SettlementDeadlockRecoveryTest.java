package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeSubmitResult;
import com.carelink.inpatient.application.discharge.DischargeModels.SubmitChargeRequest;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PayOrderView;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort.PaymentCreateRequest;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientDischargeEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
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
import com.carelink.inpatient.infrastructure.security.ActorAuthenticationToken;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * 高危 1 出院死锁修复单测：护理服务费可结算建单；未知来源提交前拦截保持未提交；
 * 存量已提交批次建单确定性失败回退未提交（恢复路径），可作废/修正后重提。
 */
class SettlementDeadlockRecoveryTest {

    private InpatientChargeItemMapper chargeMapper;
    private InpatientDischargeMapper dischargeMapper;
    private BillingPort billingPort;
    private ChargeService service;
    private InpatientEncounterEntity encounter;
    private InpatientDischargeEntity discharge;

    @BeforeEach
    void setUp() {
        InpatientEncounterMapper encounterMapper = mock(InpatientEncounterMapper.class);
        dischargeMapper = mock(InpatientDischargeMapper.class);
        chargeMapper = mock(InpatientChargeItemMapper.class);
        WardMapper wardMapper = mock(WardMapper.class);
        CareLevelAssessmentMapper careLevelAssessmentMapper = mock(CareLevelAssessmentMapper.class);
        when(careLevelAssessmentMapper.selectList(any())).thenReturn(List.of());
        billingPort = mock(BillingPort.class);
        StaffPort staffPort = mock(StaffPort.class);
        when(staffPort.getDoctorByUser(anyString()))
                .thenThrow(new DomainExceptions.ResourceNotFoundException("无医生档案"));
        when(staffPort.getNurseByUser(anyString()))
                .thenThrow(new DomainExceptions.ResourceNotFoundException("无护士档案"));
        IdempotencyGuard guard = mock(IdempotencyGuard.class);
        when(guard.execute(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(chargeMapper.updateById(any(InpatientChargeItemEntity.class))).thenAnswer(inv -> {
            InpatientChargeItemEntity row = inv.getArgument(0);
            row.setVersion((row.getVersion() == null ? 0 : row.getVersion()) + 1);
            return 1;
        });
        when(dischargeMapper.updateById(any(InpatientDischargeEntity.class))).thenAnswer(inv -> {
            InpatientDischargeEntity row = inv.getArgument(0);
            row.setVersion((row.getVersion() == null ? 0 : row.getVersion()) + 1);
            return 1;
        });
        service = new ChargeService(
                encounterMapper,
                dischargeMapper,
                chargeMapper,
                wardMapper,
                mock(BedAssignmentMapper.class),
                mock(BedMapper.class),
                mock(RoomMapper.class),
                mock(RoomTypeMapper.class),
                mock(CareLevelMapper.class),
                careLevelAssessmentMapper,
                mock(ExecutionTaskMapper.class),
                billingPort,
                mock(NotificationPort.class),
                staffPort,
                guard,
                new ObjectMapper().findAndRegisterModules(),
                mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC),
                InsuranceSplitService.withDefaults(),
                txManager);

        encounter = new InpatientEncounterEntity();
        encounter.setId(1L);
        encounter.setInpatientNo("INP-1");
        encounter.setPatientId(10001L);
        encounter.setWardId(1L);
        encounter.setStatus("IN_HOSPITAL");
        encounter.setInsuranceType("EMPLOYEE_MI");
        when(encounterMapper.selectById(1L)).thenReturn(encounter);
        when(encounterMapper.selectOne(any())).thenReturn(encounter);

        WardEntity ward = new WardEntity();
        ward.setId(1L);
        ward.setWardCode("W1");
        when(wardMapper.selectById(1L)).thenReturn(ward);
        when(wardMapper.selectOne(any())).thenReturn(ward);

        discharge = new InpatientDischargeEntity();
        discharge.setId(10L);
        discharge.setEncounterId(1L);
        discharge.setStatus("SUMMARY_PENDING");
        discharge.setSettlementStatus("UNSETTLED");
        discharge.setVersion(0);
        when(dischargeMapper.selectOne(any())).thenReturn(discharge);

        AuthenticatedActor actor = new AuthenticatedActor(
                "2001", "resident", Set.of(RoleCode.RESIDENT), Set.of("1"), null, "test", Set.of());
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private InpatientChargeItemEntity charge(String sourceType, String status) {
        InpatientChargeItemEntity row = new InpatientChargeItemEntity();
        row.setId(100L);
        row.setEncounterId(1L);
        row.setSourceType(sourceType);
        row.setItemCode("SVC-1");
        row.setItemName("护理服务");
        row.setQuantity(new BigDecimal("1.000"));
        row.setUnit("次");
        row.setUnitPrice(new BigDecimal("30.00"));
        row.setAmount(new BigDecimal("30.00"));
        row.setChargeDate(LocalDate.of(2026, 12, 25));
        row.setStatus(status);
        row.setVersion(0);
        when(chargeMapper.selectByEncounterForUpdate(1L)).thenReturn(List.of(row));
        when(chargeMapper.selectList(any())).thenReturn(List.of());
        return row;
    }

    @Test
    @DisplayName("护理服务费 NURSING_SERVICE 提交结算建单成功，缴费类型 CARE_FEE")
    void nursingServiceChargeSettlesAsCareFee() {
        InpatientChargeItemEntity row = charge("NURSING_SERVICE", "UNBILLED");
        when(billingPort.createPayOrder(any(), anyString())).thenAnswer(inv -> {
            PaymentCreateRequest request = inv.getArgument(0);
            return new PayOrderView("PAY-1", request.bizType(), request.bizOrderNo(),
                    request.amount(), "PENDING_PAYMENT");
        });

        ChargeSubmitResult result = service.submit("1", "idem-nursing-1",
                new SubmitChargeRequest(List.of(), "10001"));

        assertThat(result.payOrderNo()).isEqualTo("PAY-1");
        assertThat(row.getStatus()).isEqualTo("SUBMITTED");
        assertThat(row.getPayOrderNo()).isEqualTo("PAY-1");
        assertThat(discharge.getSettlementStatus()).isEqualTo("SETTLING");
        ArgumentCaptor<PaymentCreateRequest> captor =
                ArgumentCaptor.forClass(PaymentCreateRequest.class);
        verify(billingPort).createPayOrder(captor.capture(), anyString());
        assertThat(captor.getValue().items()).hasSize(1);
        assertThat(captor.getValue().items().get(0).itemType()).isEqualTo("CARE_FEE");
    }

    @Test
    @DisplayName("未知费用来源提交前拦截：费用保持未提交可作废，不调用缴费建单")
    void unknownSourceRejectedBeforeSubmit() {
        InpatientChargeItemEntity row = charge("UNKNOWN_SOURCE", "UNBILLED");

        assertThatThrownBy(() -> service.submit("1", "idem-unknown-1",
                new SubmitChargeRequest(List.of(), "10001")))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("未知费用来源类型");

        assertThat(row.getStatus()).isEqualTo("UNBILLED");
        assertThat(row.getSettlementNo()).isNull();
        assertThat(discharge.getSettlementNo()).isNull();
        assertThat(discharge.getStatus()).isEqualTo("SUMMARY_PENDING");
        verify(billingPort, never()).createPayOrder(any(), anyString());
    }

    @Test
    @DisplayName("存量已提交批次建单失败回退未提交：费用与出院流程恢复可重提状态")
    void stuckSubmittedBatchRollsBackToUnbilled() {
        InpatientChargeItemEntity row = charge("UNKNOWN_SOURCE", "SUBMITTED");
        row.setSettlementNo("SET-STUCK");
        row.setSubmittedAt(LocalDateTime.of(2026, 12, 25, 1, 0));
        discharge.setStatus("SETTLEMENT_PENDING");
        discharge.setSettlementStatus("SETTLING");
        discharge.setSettlementNo("SET-STUCK");
        discharge.setPayerUserId(10001L);
        discharge.setSettlementAmount(new BigDecimal("30.00"));

        assertThatThrownBy(() -> service.submit("1", "idem-stuck-1",
                new SubmitChargeRequest(List.of(), "10001")))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("未知费用来源类型");

        assertThat(row.getStatus()).isEqualTo("UNBILLED");
        assertThat(row.getSettlementNo()).isNull();
        assertThat(row.getSubmittedAt()).isNull();
        assertThat(row.getPayOrderNo()).isNull();
        assertThat(discharge.getStatus()).isEqualTo("SUMMARY_PENDING");
        assertThat(discharge.getSettlementStatus()).isEqualTo("UNSETTLED");
        assertThat(discharge.getSettlementNo()).isNull();
        assertThat(discharge.getSettlementAmount()).isNull();
        assertThat(discharge.getPayerUserId()).isNull();
    }

    @Test
    @DisplayName("回填缴费单号撞唯一键转 409 业务冲突，不以 500 暴露")
    void backfillDuplicatePayOrderNoBecomesStateConflict() {
        charge("NURSING_SERVICE", "UNBILLED");
        when(billingPort.createPayOrder(any(), anyString())).thenAnswer(inv -> {
            PaymentCreateRequest request = inv.getArgument(0);
            return new PayOrderView("PAY-1", request.bizType(), request.bizOrderNo(),
                    request.amount(), "PENDING_PAYMENT");
        });
        // 准备阶段（payOrderNo 为空）正常落盘；回填 PAY-1 时模拟
        // uk_discharge_pay_order_no 已被已出院患者占用。
        when(dischargeMapper.updateById(any(InpatientDischargeEntity.class))).thenAnswer(inv -> {
            InpatientDischargeEntity row = inv.getArgument(0);
            if (row.getPayOrderNo() != null) {
                throw new DuplicateKeyException(
                        "Unique index or primary key violation: uk_discharge_pay_order_no PAY-1");
            }
            row.setVersion((row.getVersion() == null ? 0 : row.getVersion()) + 1);
            return 1;
        });

        assertThatThrownBy(() -> service.submit("1", "idem-dup-pay-1",
                new SubmitChargeRequest(List.of(), "10001")))
                .isInstanceOf(DomainExceptions.StateConflictException.class)
                .hasMessageContaining("缴费单号已被其他结算记录占用");
    }
}
