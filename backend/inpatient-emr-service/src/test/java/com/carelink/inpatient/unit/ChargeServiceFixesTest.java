package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.discharge.ChargeService;
import com.carelink.inpatient.application.discharge.DischargeModels.AdjustChargeRequest;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeGenerateResult;
import com.carelink.inpatient.application.discharge.DischargeModels.ChargeItem;
import com.carelink.inpatient.application.discharge.DischargeModels.GenerateChargeRequest;
import com.carelink.inpatient.application.discharge.InsuranceSplitService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.idempotency.IdempotencyGuard;
import com.carelink.inpatient.infrastructure.integration.port.BillingPort;
import com.carelink.inpatient.infrastructure.integration.port.NotificationPort;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.CareLevelEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientChargeItemEntity;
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
 * 费用三项修复单测：作废日费 force 重生成恢复、费用调整单字段反算。
 * 405/404/415 映射见 GlobalExceptionHandlerTest。
 */
class ChargeServiceFixesTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 24);

    private InpatientEncounterMapper encounterMapper;
    private InpatientChargeItemMapper chargeMapper;
    private BedAssignmentMapper assignmentMapper;
    private CareLevelMapper careLevelMapper;
    private ChargeService service;
    private InpatientEncounterEntity encounter;

    @BeforeEach
    void setUp() {
        encounterMapper = mock(InpatientEncounterMapper.class);
        chargeMapper = mock(InpatientChargeItemMapper.class);
        assignmentMapper = mock(BedAssignmentMapper.class);
        careLevelMapper = mock(CareLevelMapper.class);
        CareLevelAssessmentMapper careLevelAssessmentMapper = mock(CareLevelAssessmentMapper.class);
        when(careLevelAssessmentMapper.selectList(any())).thenReturn(List.of());
        IdempotencyGuard guard = mock(IdempotencyGuard.class);
        when(guard.execute(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        // 模拟 MyBatis-Plus @Version 乐观锁 updateById：成功并递增 version。
        when(chargeMapper.updateById(any(InpatientChargeItemEntity.class))).thenAnswer(inv -> {
            InpatientChargeItemEntity row = inv.getArgument(0);
            row.setVersion((row.getVersion() == null ? 0 : row.getVersion()) + 1);
            return 1;
        });
        service = new ChargeService(
                encounterMapper,
                mock(InpatientDischargeMapper.class),
                chargeMapper,
                mock(WardMapper.class),
                assignmentMapper,
                mock(BedMapper.class),
                mock(RoomMapper.class),
                mock(RoomTypeMapper.class),
                careLevelMapper,
                careLevelAssessmentMapper,
                mock(ExecutionTaskMapper.class),
                mock(BillingPort.class),
                mock(NotificationPort.class),
                mock(StaffPort.class),
                guard,
                new ObjectMapper().findAndRegisterModules(),
                mock(SqlSession.class),
                Clock.fixed(Instant.parse("2026-12-24T00:00:00Z"), ZoneOffset.UTC),
                InsuranceSplitService.withDefaults(),
                txManager);

        encounter = new InpatientEncounterEntity();
        encounter.setId(1L);
        encounter.setInpatientNo("INP-1");
        encounter.setWardId(1L);
        encounter.setCareLevelId(9L);
        encounter.setStatus("IN_HOSPITAL");
        encounter.setInsuranceType("EMPLOYEE_MI");
        when(encounterMapper.selectById(1L)).thenReturn(encounter);
        when(encounterMapper.selectOne(any())).thenReturn(encounter);
        when(assignmentMapper.selectList(any())).thenReturn(List.of());
        CareLevelEntity careLevel = new CareLevelEntity();
        careLevel.setId(9L);
        careLevel.setDailyFee(new BigDecimal("50.00"));
        when(careLevelMapper.selectById(9L)).thenReturn(careLevel);

        AuthenticatedActor actor = new AuthenticatedActor(
                "2001", "resident", Set.of(RoleCode.RESIDENT), Set.of("1"), null, "test", Set.of());
        SecurityContextHolder.getContext().setAuthentication(new ActorAuthenticationToken(actor));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private InpatientChargeItemEntity voidedCareRow() {
        InpatientChargeItemEntity row = new InpatientChargeItemEntity();
        row.setId(100L);
        row.setEncounterId(1L);
        row.setChargeKey("CARE:1:" + DAY);
        row.setSourceType("CARE_DAILY");
        row.setSourceId(9L);
        row.setItemCode("CARE");
        row.setItemName("护理费");
        row.setQuantity(new BigDecimal("1.000"));
        row.setUnit("日");
        row.setUnitPrice(new BigDecimal("40.00"));
        row.setAmount(new BigDecimal("40.00"));
        row.setChargeDate(DAY);
        row.setStatus("VOID");
        row.setVoidReason("误收");
        row.setSettlementNo("SET-OLD");
        row.setPayOrderNo("PAY-OLD");
        row.setExternalBatchNo("EXT-OLD");
        row.setSubmittedAt(LocalDateTime.of(2026, 12, 24, 1, 0));
        row.setSettledAt(LocalDateTime.of(2026, 12, 24, 2, 0));
        row.setVersion(3);
        when(chargeMapper.selectByChargeKeyForUpdate(anyString())).thenReturn(row);
        return row;
    }

    @Test
    void voidedDailyChargeIsRestoredByForceRegenerateAtCurrentPrice() {
        InpatientChargeItemEntity row = voidedCareRow();

        ChargeGenerateResult result = service.generate("1", "idem-force-1",
                new GenerateChargeRequest(DAY, DAY, true));

        assertThat(result.generatedCount()).isEqualTo(1);
        assertThat(result.totalAmount()).isEqualByComparingTo("50.00");
        assertThat(row.getStatus()).isEqualTo("UNBILLED");
        assertThat(row.getAmount()).isEqualByComparingTo("50.00");
        assertThat(row.getUnitPrice()).isEqualByComparingTo("50.00");
        assertThat(row.getVoidReason()).isNull();
        assertThat(row.getSettlementNo()).isNull();
        assertThat(row.getPayOrderNo()).isNull();
        assertThat(row.getExternalBatchNo()).isNull();
        assertThat(row.getSubmittedAt()).isNull();
        assertThat(row.getSettledAt()).isNull();
        // 按当前价重算拆分：职工医保报销 80%
        assertThat(row.getSelfPayAmount()).isEqualByComparingTo("10.00");
        assertThat(row.getReimbursableAmount()).isEqualByComparingTo("40.00");
        assertThat(row.getVersion()).isEqualTo(4);
        verify(chargeMapper, never()).insert(any(InpatientChargeItemEntity.class));
    }

    @Test
    void repeatedForceRegenerateDoesNotDoubleAmount() {
        InpatientChargeItemEntity row = voidedCareRow();

        service.generate("1", "idem-force-1", new GenerateChargeRequest(DAY, DAY, true));
        ChargeGenerateResult second = service.generate("1", "idem-force-2",
                new GenerateChargeRequest(DAY, DAY, true));

        assertThat(second.totalAmount()).isEqualByComparingTo("50.00");
        assertThat(row.getStatus()).isEqualTo("UNBILLED");
        assertThat(row.getAmount()).isEqualByComparingTo("50.00");
        verify(chargeMapper, never()).insert(any(InpatientChargeItemEntity.class));
    }

    @Test
    void nonForceGenerateDoesNotReviveVoidedDailyCharge() {
        InpatientChargeItemEntity row = voidedCareRow();

        ChargeGenerateResult result = service.generate("1", "idem-normal-1",
                new GenerateChargeRequest(DAY, DAY, false));

        assertThat(result.generatedCount()).isZero();
        assertThat(result.totalAmount()).isEqualByComparingTo("0.00");
        assertThat(row.getStatus()).isEqualTo("VOID");
        assertThat(row.getVoidReason()).isEqualTo("误收");
        verify(chargeMapper, never()).updateById(any(InpatientChargeItemEntity.class));
        verify(chargeMapper, never()).insert(any(InpatientChargeItemEntity.class));
    }

    @Test
    void forceGenerateDoesNotTouchSubmittedCharge() {
        InpatientChargeItemEntity row = voidedCareRow();
        row.setStatus("SUBMITTED");

        ChargeGenerateResult result = service.generate("1", "idem-force-sub",
                new GenerateChargeRequest(DAY, DAY, true));

        assertThat(result.generatedCount()).isZero();
        assertThat(row.getStatus()).isEqualTo("SUBMITTED");
        assertThat(row.getAmount()).isEqualByComparingTo("40.00");
        verify(chargeMapper, never()).updateById(any(InpatientChargeItemEntity.class));
    }

    // ---- 费用调整反算 ----

    private InpatientChargeItemEntity adjustableRow(String quantity, String unitPrice, String amount) {
        InpatientChargeItemEntity row = new InpatientChargeItemEntity();
        row.setId(100L);
        row.setEncounterId(1L);
        row.setSourceType("ORDER_ITEM");
        row.setItemCode("LAB-X");
        row.setItemName("检验");
        row.setQuantity(new BigDecimal(quantity));
        row.setUnitPrice(new BigDecimal(unitPrice));
        row.setAmount(new BigDecimal(amount));
        row.setChargeDate(DAY);
        row.setStatus("UNBILLED");
        row.setVersion(1);
        when(chargeMapper.selectById(100L)).thenReturn(row);
        when(chargeMapper.selectByIdForUpdate(100L)).thenReturn(row);
        return row;
    }

    private ChargeItem adjust(String quantity, String unitPrice, String amount) {
        return service.adjust("100", "idem-adjust-" + System.nanoTime(), new AdjustChargeRequest(
                quantity == null ? null : new BigDecimal(quantity),
                unitPrice == null ? null : new BigDecimal(unitPrice),
                amount == null ? null : new BigDecimal(amount),
                "调整", 1));
    }

    @Test
    void adjustAmountOnlyDerivesUnitPriceFromExistingQuantity() {
        InpatientChargeItemEntity row = adjustableRow("2.000", "10.00", "20.00");
        ChargeItem item = adjust(null, null, "25.00");
        assertThat(item.quantity()).isEqualByComparingTo("2.000");
        assertThat(item.unitPrice()).isEqualByComparingTo("12.50");
        assertThat(item.amount()).isEqualByComparingTo("25.00");
        assertThat(row.getUnitPrice()).isEqualByComparingTo("12.50");
    }

    @Test
    void adjustAmountOnlyWithinOneCentToleranceKeepsGivenAmount() {
        adjustableRow("3.000", "10.00", "30.00");
        // 10.00 / 3 = 3.33，3.33×3=9.99，与金额差 0.01 在容差内，金额以传入为准。
        ChargeItem item = adjust(null, null, "10.00");
        assertThat(item.unitPrice()).isEqualByComparingTo("3.33");
        assertThat(item.amount()).isEqualByComparingTo("10.00");
    }

    @Test
    void adjustAmountOnlyBeyondToleranceAsksForUnitPriceToo() {
        adjustableRow("6.000", "10.00", "60.00");
        // 10.00 / 6 = 1.67，1.67×6=10.02，差 0.02 超容差。
        assertThatThrownBy(() -> adjust(null, null, "10.00"))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("同时传 unitPrice");
    }

    @Test
    void adjustUnitPriceOnlyDerivesAmountFromExistingQuantity() {
        adjustableRow("2.000", "10.00", "20.00");
        ChargeItem item = adjust(null, "12.50", null);
        assertThat(item.quantity()).isEqualByComparingTo("2.000");
        assertThat(item.amount()).isEqualByComparingTo("25.00");
    }

    @Test
    void adjustQuantityOnlyDerivesAmountFromExistingUnitPrice() {
        adjustableRow("2.000", "10.00", "20.00");
        ChargeItem item = adjust("3.000", null, null);
        assertThat(item.unitPrice()).isEqualByComparingTo("10.00");
        assertThat(item.amount()).isEqualByComparingTo("30.00");
    }

    @Test
    void adjustTwoFieldsDerivesTheThird() {
        adjustableRow("2.000", "10.00", "20.00");
        ChargeItem byQuantityAndPrice = adjust("4.000", "12.50", null);
        assertThat(byQuantityAndPrice.amount()).isEqualByComparingTo("50.00");
    }

    @Test
    void adjustAmountAndUnitPriceDerivesQuantity() {
        adjustableRow("2.000", "10.00", "20.00");
        ChargeItem item = adjust(null, "12.50", "25.00");
        assertThat(item.quantity()).isEqualByComparingTo("2.000");
        assertThat(item.amount()).isEqualByComparingTo("25.00");
    }

    @Test
    void adjustAllThreeStillRequiresExactReconciliation() {
        adjustableRow("2.000", "10.00", "20.00");
        ChargeItem ok = adjust("2.000", "12.50", "25.00");
        assertThat(ok.amount()).isEqualByComparingTo("25.00");

        adjustableRow("2.000", "10.00", "20.00");
        assertThatThrownBy(() -> adjust("2.000", "12.50", "26.00"))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("金额必须等于单价乘数量");
    }

    @Test
    void adjustWithNoFieldIsRejected() {
        adjustableRow("2.000", "10.00", "20.00");
        assertThatThrownBy(() -> adjust(null, null, null))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .hasMessageContaining("至少传一个");
    }
}
